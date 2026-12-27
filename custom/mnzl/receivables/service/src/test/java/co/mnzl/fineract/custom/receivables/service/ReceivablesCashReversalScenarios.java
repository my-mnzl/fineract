/**
 * Licensed to the Apache Software Foundation (ASF) under one
 * or more contributor license agreements. See the NOTICE file
 * distributed with this work for additional information
 * regarding copyright ownership. The ASF licenses this file
 * to you under the Apache License, Version 2.0 (the
 * "License"); you may not use this file except in compliance
 * with the License. You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing,
 * software distributed under the License is distributed on an
 * "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
 * KIND, either express or implied. See the License for the
 * specific language governing permissions and limitations
 * under the License.
 */
package co.mnzl.fineract.custom.receivables.service;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * A cheque marked as cleared by mistake is undone in two commands: the collection, then the cash receipt behind it. The
 * bank and the unapplied cash end where they started, the instalment is owed again, and the receipt can never be used.
 */
final class ReceivablesCashReversalScenarios {

    private static final String PREFIX = ReceivablesDatabaseIntegrationTest.PREFIX;
    private static final String ID = "cash-reversal-account";
    private static final String OTHER = "cash-reversal-other";

    private final ReceivablesDatabaseIntegrationTest harness;
    private JsonNode clearedPart;
    private JsonNode clearedRest;

    ReceivablesCashReversalScenarios(ReceivablesDatabaseIntegrationTest harness) {
        this.harness = harness;
    }

    void verify() throws Exception {
        harness.purchase(ID, "50000", "50000");
        harness.purchase(OTHER, "50000", "50000");
        harness.moveDate(harness.today.plusDays(45));
        mistakenCheque();
        freshReceiptCollectsNormally();
        everyAllocationIsNamed();
        reversedReceiptCannotBeRecovered();
        monthCloses();
    }

    private void mistakenCheque() throws Exception {
        long bank = glBalance("bank");
        long unapplied = glBalance("cashUnapplied");
        long accountBank = balance(controls("&accountId=" + ID), "bank");
        JsonNode receipt = execute(harness.receiptCommand("mistaken-receipt", ID, "50000"));
        JsonNode collected = execute(collect("mistaken-collect", "mistaken-receipt", "50000"));

        ObjectNode reversal = reverseCash("mistaken-cash-reversal", "mistaken-receipt", ID, "mistaken-receipt-allocation");
        refused(reversal, 409, "RECOVERY_REQUIRED");
        execute(reverseCollection("mistaken-collect-reversal", "mistaken-collect", collected));

        refused(reverseCash("wrong-allocation", "mistaken-receipt", ID, "another-allocation"), 409, "SOURCE_CHANGED");
        refused(reverseCash("extra-allocation", "mistaken-receipt", ID, "mistaken-receipt-allocation", "another-allocation"), 409,
                "SOURCE_CHANGED");
        refused(reverseCash("repeated-allocation", "mistaken-receipt", ID, "mistaken-receipt-allocation", "mistaken-receipt-allocation"),
                409, "SOURCE_CHANGED");
        refused(reverseCash("wrong-subject", "mistaken-receipt", OTHER, "mistaken-receipt-allocation"), 409, "SOURCE_CHANGED");
        refused(reverseCash("unknown-receipt", "no-such-receipt", ID, "mistaken-receipt-allocation"), 409, "SOURCE_CHANGED");
        refused(reverseCash("outgoing-movement", ID + "-cash", ID, ID + "-advance"), 422, "BANK_PROOF_MISMATCH");
        ObjectNode versioned = reverseCash("versioned-reversal", "mistaken-receipt", ID, "mistaken-receipt-allocation");
        versioned.put("expectedVersion", harness.version(ID));
        refused(versioned, 409, "ACCOUNT_VERSION_CHANGED");
        ObjectNode foreign = reverseCash("foreign-reversal", "mistaken-receipt", ID, "mistaken-receipt-allocation");
        ((ObjectNode) foreign.get("scope")).put("developerOrganizationId", "other-developer");
        refused(foreign, 403, "OWNERSHIP_CONFLICT");
        ObjectNode dated = reverseCash("corrected-reversal", "mistaken-receipt", ID, "mistaken-receipt-allocation");
        String today = harness.today.toString();
        dated.put("executionMode", "CORRECTION");
        dated.set("executionAuthorization", harness.json.value(Map.of("authorizationId", "cash-reversal-grant", "scopeHash", "0".repeat(64),
                "approvedBy", "1", "effectiveFrom", today, "effectiveThrough", today)));
        harness.issueHistory(dated);
        refused(dated, 409, "APPROVAL_SCOPE_CHANGED");

        String version = harness.version(ID);
        JsonNode reversed = execute(reversal);
        assertThat(reversed.path("commandType").asText()).isEqualTo("REVERSE_CASH_MOVEMENT");
        assertThat(reversed.path("nativeTransactionIds")).isEmpty();
        assertThat(reversed.path("financialEventIds")).hasSize(1);
        JsonNode event = event(reversed);
        assertThat(event.path("sourceKind").asText()).isEqualTo("CASH");
        assertThat(event.path("reversalOfEventId")).isEqualTo(receipt.path("financialEventIds").get(0));
        assertThat(event.path("allocationIds")).isEqualTo(harness.json.value(List.of("mistaken-receipt-allocation")));
        assertThat(event.path("bankMovements")).isEmpty();
        assertThat(event.path("positionsAfter")).isEmpty();
        assertThat(lines(event)).containsExactly("cashUnapplied DEBIT 50000 " + ID + " deal CASH",
                "bank CREDIT 50000 " + ID + " deal CASH");

        assertThat(glBalance("bank")).isEqualTo(bank);
        assertThat(glBalance("cashUnapplied")).isEqualTo(unapplied);
        assertThat(harness.version(ID)).isEqualTo(version);
        assertThat(outstanding()).isEqualTo("100000");
        JsonNode controls = controls("&accountId=" + ID);
        assertThat(balance(controls, "installmentDues")).isEqualTo(50000);
        assertThat(balance(controls, "cashUnapplied")).isZero();
        assertThat(balance(controls, "bank")).isEqualTo(accountBank);
        controls("");

        // Sending the reversal again returns the saved result; a new one for the same receipt is refused.
        Map<String, Long> counts = harness.counts();
        assertThat(execute(reversal)).isEqualTo(reversed);
        assertThat(harness.counts()).isEqualTo(counts);
        refused(reverseCash("second-cash-reversal", "mistaken-receipt", ID, "mistaken-receipt-allocation"), 409, "SOURCE_CHANGED");
        refused(collect("collect-reversed-receipt", "mistaken-receipt", "50000"), 422, "BANK_PROOF_MISMATCH");
    }

    private void freshReceiptCollectsNormally() throws Exception {
        execute(harness.receiptCommand("cleared-receipt", ID, "50000"));
        clearedPart = execute(collect("cleared-collect-part", "cleared-receipt", "20000"));
        refused(reverseCash("partly-applied", "cleared-receipt", ID, "cleared-receipt-allocation"), 409, "RECOVERY_REQUIRED");
        clearedRest = execute(collect("cleared-collect-rest", "cleared-receipt", "30000"));
        assertThat(outstanding()).isEqualTo("50000");
        assertThat(balance(controls("&accountId=" + ID), "installmentDues")).isZero();
    }

    private void everyAllocationIsNamed() throws Exception {
        ObjectNode receipt = harness.receiptCommand("split-receipt", ID, "300");
        ObjectNode source = (ObjectNode) receipt.get("source");
        ObjectNode first = (ObjectNode) source.get("allocations").get(0);
        first.put("amountMinor", "100");
        ObjectNode second = first.deepCopy();
        second.put("allocationId", "split-receipt-second");
        second.put("amountMinor", "200");
        source.set("allocations", harness.json.value(List.of(first, second)));
        execute(receipt);
        refused(reverseCash("split-one", "split-receipt", ID, "split-receipt-allocation"), 409, "SOURCE_CHANGED");
        JsonNode event = event(execute(reverseCash("split-both", "split-receipt", ID, "split-receipt-second", "split-receipt-allocation")));
        assertThat(lines(event)).containsExactlyInAnyOrder("cashUnapplied DEBIT 100 " + ID + " deal CASH",
                "bank CREDIT 100 " + ID + " deal CASH", "cashUnapplied DEBIT 200 " + ID + " deal CASH",
                "bank CREDIT 200 " + ID + " deal CASH");
    }

    /** A recovery names a bank allocation rather than a receipt; it cannot use a reversed one either. */
    private void reversedReceiptCannotBeRecovered() throws Exception {
        String writtenOff = "modified-account";
        execute(recoveryReceipt("reversed-recovery", writtenOff));
        execute(reverseCash("reversed-recovery-reversal", "reversed-recovery", writtenOff, "reversed-recovery-allocation"));
        refused(recover("recover-reversed", "reversed-recovery", writtenOff), 422, "BANK_PROOF_MISMATCH");
        execute(recoveryReceipt("good-recovery", writtenOff));
        execute(recover("recover-good", "good-recovery", writtenOff));
    }

    private void monthCloses() throws Exception {
        execute(harness.receiptCommand("closed-month-receipt", ID, "700"));
        LocalDate reversedOn = harness.today;
        LocalDate boundary = reversedOn.withDayOfMonth(1).plusMonths(1);
        String period = reversedOn.toString().substring(0, 7);
        harness.moveDate(boundary);
        String watermark = watermark();
        JsonNode proof = harness.request("GET", PREFIX + "/period-activity-proof?postingPeriod=" + period + "&eventWatermark=" + watermark,
                null, 200);
        assertThat(proof.path("observedGl").path("count").asLong()).isPositive();
        JsonNode prepared = execute(close(period, boundary, "PREPARE", watermark));
        JsonNode frozen = harness.request("GET", PREFIX + "/controls?businessDate=" + boundary
                + "&boundarySide=BEFORE_EVENTS&eventWatermark=" + prepared.path("eventWatermark").asText(), null, 200);
        assertBalanced(frozen);
        execute(close(period, boundary, "FINALIZE", prepared.path("eventWatermark").asText()));

        // A receipt from the closed month is reversed today, never back in its own month.
        ObjectNode late = reverseCash("closed-month-reversal", "closed-month-receipt", ID, "closed-month-receipt-allocation");
        ObjectNode backdated = late.deepCopy();
        backdated.put("businessDate", reversedOn.toString());
        refused(backdated, 409, "PERIOD_CLOSED");
        assertThat(event(execute(late)).path("postingPeriod").asText()).isEqualTo(boundary.toString().substring(0, 7));
        controls("");

        // A collection from the closed month is undone today too, and then the receipt behind it.
        String openMonth = boundary.toString().substring(0, 7);
        long bank = glBalance("bank");
        long unapplied = glBalance("cashUnapplied");
        assertThat(outstanding()).isEqualTo("50000");
        assertThat(event(clearedPart).path("postingPeriod").asText()).isEqualTo(period);
        assertThat(event(clearedRest).path("postingPeriod").asText()).isEqualTo(period);
        List<List<String>> closedJournal = journalBefore(boundary);
        assertThat(closedJournal).isNotEmpty();
        ObjectNode rest = reverseCollection("closed-month-rest-reversal", "cleared-collect-rest", clearedRest);
        ObjectNode backdatedRest = rest.deepCopy();
        backdatedRest.put("businessDate", reversedOn.toString());
        refused(backdatedRest, 409, "PERIOD_CLOSED");
        assertThat(event(execute(rest)).path("postingPeriod").asText()).isEqualTo(openMonth);
        assertThat(outstanding()).isEqualTo("80000");
        controls("");
        execute(reverseCollection("closed-month-part-reversal", "cleared-collect-part", clearedPart));
        assertThat(outstanding()).isEqualTo("100000");
        assertThat(balance(controls("&accountId=" + ID), "installmentDues")).isEqualTo(50000);
        execute(reverseCash("closed-month-cash-reversal", "cleared-receipt", ID, "cleared-receipt-allocation"));
        assertThat(glBalance("bank")).isEqualTo(bank - 50000);
        assertThat(glBalance("cashUnapplied")).isEqualTo(unapplied);
        controls("");
        assertThat(journalBefore(boundary)).isEqualTo(closedJournal);
    }

    private ObjectNode reverseCash(String operation, String original, String subject, String... allocations) {
        ObjectNode reverse = harness.command("REVERSE_CASH_MOVEMENT", operation, subject, "RECEIVABLE");
        reverse.put("originalOperationId", original);
        reverse.set("allocationIds", harness.json.value(List.of(allocations)));
        reverse.put("reasonCode", "cheque-not-cleared");
        return reverse;
    }

    private ObjectNode collect(String operation, String receipt, String amount) throws Exception {
        ObjectNode collect = harness.command("COLLECT", operation, ID, "RECEIVABLE");
        collect.put("expectedVersion", harness.version(ID));
        collect.set("allocations", harness.json.value(List.of(Map.of("allocationId", operation + "-allocation", "cashMovementId", receipt,
                "cashflowId", ID + "-0", "installmentId", ID + "-0", "instrumentId", "cheque", "amountMinor", amount))));
        return collect;
    }

    private ObjectNode reverseCollection(String operation, String original, JsonNode collected) throws Exception {
        ObjectNode reverse = harness.command("REVERSE_COLLECTION", operation, ID, "RECEIVABLE");
        reverse.put("expectedVersion", harness.version(ID));
        reverse.put("originalOperationId", original);
        reverse.set("nativeTransactionId", collected.path("nativeTransactionIds").get(0));
        reverse.set("allocationIds", harness.json.value(List.of(original + "-allocation")));
        reverse.put("reasonCode", "cheque-not-cleared");
        return reverse;
    }

    private ObjectNode recoveryReceipt(String operation, String account) {
        ObjectNode receipt = harness.receiptCommand(operation, account, "100");
        ((ObjectNode) receipt.get("source").get("allocations").get(0)).put("payerReferenceId", account + "-customer");
        return receipt;
    }

    private ObjectNode recover(String operation, String receipt, String account) throws Exception {
        ObjectNode recovery = harness.command("RECOVER_WRITTEN_OFF", operation, account, "RECEIVABLE");
        recovery.put("expectedVersion", harness.version(account));
        recovery.put("originalWriteOffOperationId", "write-off");
        recovery.put("cashMovementId", receipt);
        recovery.put("bankAllocationId", receipt + "-allocation");
        recovery.put("amountMinor", "100");
        recovery.put("payer", "BORROWER");
        recovery.put("payerReferenceId", account + "-customer");
        recovery.set("legalRightsEvidenceIds", harness.json.value(List.of("retained-legal-rights")));
        return recovery;
    }

    private ObjectNode close(String period, LocalDate boundary, String phase, String watermark) {
        boolean prepare = phase.equals("PREPARE");
        ObjectNode close = harness.command("CLOSE_PERIOD", "cash-reversal-close-" + phase, period, "PERIOD");
        close.remove("scope");
        close.put("phase", phase);
        close.put("expectedVersion", prepare ? "0" : "1");
        close.put("periodId", period);
        close.put("boundaryDate", boundary.toString());
        close.put("eventWatermark", watermark);
        close.put("sourceCutoffHash", "0".repeat(64));
        close.set("forecastIds", harness.json.value(List.of()));
        if (!prepare) {
            close.put("reconciliationId", "cash-reversal-reconciliation");
        }
        return close;
    }

    private JsonNode execute(ObjectNode command) throws Exception {
        return harness.request("POST", PREFIX + "/commands", command, 200);
    }

    private void refused(ObjectNode command, int status, String code) throws Exception {
        Map<String, Long> counts = harness.counts();
        assertThat(harness.request("POST", PREFIX + "/commands", command, status).path("code").asText())
                .describedAs(command.path("operationId").asText()).isEqualTo(code);
        assertThat(harness.counts()).isEqualTo(counts);
    }

    private JsonNode event(JsonNode operation) throws Exception {
        return harness.json.read(harness.queryText("select event_json from m_mnzl_r_event where record_key=?",
                operation.path("financialEventIds").get(0).asText()));
    }

    private static List<String> lines(JsonNode event) {
        List<String> lines = new ArrayList<>();
        for (JsonNode line : event.path("journalLines")) {
            lines.add(String.join(" ", line.path("accountKey").asText(), line.path("side").asText(), line.path("amountMinor").asText(),
                    line.path("accountId").asText(), line.path("dealId").asText(), line.path("component").asText()));
        }
        return lines;
    }

    private String watermark() throws Exception {
        return harness.request("GET", PREFIX + "/capabilities", null, 200).path("currentEventWatermark").asText();
    }

    private String outstanding() throws Exception {
        return harness.request("GET", PREFIX + "/accounts/" + ID, null, 200).path("position").path("contractualOutstandingMinor").asText();
    }

    private long glBalance(String account) throws Exception {
        return harness.queryLong(
                "select coalesce(sum(case when type_enum=2 then amount*100 else -amount*100 end),0) from acc_gl_journal_entry where account_id="
                        + harness.accounts.get(account));
    }

    /** Every journal line dated before the given day, in full, so a moved or rewritten line shows as a difference. */
    private List<List<String>> journalBefore(LocalDate date) throws Exception {
        return harness.queryRows("select id,entry_date,account_id,type_enum,amount,transaction_id,reversed,reversal_id"
                + " from acc_gl_journal_entry where entry_date<? order by id", date);
    }

    private JsonNode controls(String filter) throws Exception {
        JsonNode controls = harness.request("GET",
                PREFIX + "/controls?businessDate=" + harness.today + "&boundarySide=AFTER_EVENTS" + filter, null, 200);
        assertBalanced(controls);
        return controls;
    }

    private static void assertBalanced(JsonNode controls) {
        assertThat(controls.path("balances")).isNotEmpty();
        for (JsonNode balance : controls.path("balances")) {
            assertThat(balance.path("differenceMinor").asText()).describedAs(balance.path("accountKey").asText()).isEqualTo("0");
        }
    }

    private static long balance(JsonNode controls, String semantic) {
        for (JsonNode balance : controls.path("balances")) {
            if (balance.path("accountKey").asText().equals(semantic)) {
                return balance.path("nativeGlMinor").asLong();
            }
        }
        throw new AssertionError("Missing native control " + semantic);
    }
}
