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

import co.mnzl.fineract.receivables.math.CreditAndFunding;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.math.BigInteger;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;

/**
 * A purchase recorded months after its sale, with the payments its customer made in between replayed at their real
 * dates: each month's receipts go in, then the month is closed, then the next month's. A replayed receipt and its
 * collection are dated the day the money landed, by a grant for that day, and the book stays in balance at every month
 * end. A payment cannot be replayed before its cheque was due, nor into a closed month, nor once the account has taken
 * an entry dated today.
 */
final class ReceivablesHistoricalCollectionScenarios {

    private static final String PREFIX = ReceivablesDatabaseIntegrationTest.PREFIX;
    private static final String ID = "replayed-account";
    private static final String DEAL = "replayed-deal";

    private final ReceivablesDatabaseIntegrationTest harness;

    ReceivablesHistoricalCollectionScenarios(ReceivablesDatabaseIntegrationTest harness) {
        this.harness = harness;
    }

    void verify() throws Exception {
        // Sold on the 2nd of a month. Its first cheque fell due and was paid that month, its second the month after.
        LocalDate sold = harness.today.withDayOfMonth(1).plusMonths(1).plusDays(1);
        LocalDate firstDue = sold.plusDays(10);
        LocalDate firstPaid = firstDue.plusDays(2);
        LocalDate firstMonthEnd = sold.withDayOfMonth(1).plusMonths(1);
        LocalDate secondDue = firstMonthEnd.plusDays(9);
        LocalDate secondMonthEnd = firstMonthEnd.plusMonths(1);
        // It is entered two months later, with nothing closed since its sale.
        harness.moveDate(secondMonthEnd.plusDays(5));

        ObjectNode book = book(sold, firstDue, secondDue);
        harness.request("POST", PREFIX + "/commands", book, 200);
        BigInteger first = new BigInteger(book.path("basis").path("cashflows").get(0).path("amountMinor").asText());
        BigInteger second = new BigInteger(book.path("basis").path("cashflows").get(1).path("amountMinor").asText());
        BigInteger part = second.divide(BigInteger.TWO);

        // The first month: its receipt and its collection, dated the day the money landed.
        replayReceipt("replayed-receipt-1", firstPaid, first);
        // A cheque is not collected before it is due: the second cannot be taken on the first's day.
        ObjectNode early = collect("replayed-early", firstPaid, "replayed-receipt-1", 1, BigInteger.ONE);
        harness.issueHistory(early);
        Map<String, Long> beforeEarly = harness.counts();
        assertThat(harness.request("POST", PREFIX + "/commands", early, 409, 422).path("code").asText()).isEqualTo("SOURCE_CHANGED");
        assertThat(harness.counts()).isEqualTo(beforeEarly);
        ObjectNode firstCollection = collect("replayed-collect-1", firstPaid, "replayed-receipt-1", 0, first);
        harness.issueHistory(firstCollection);
        JsonNode collected = harness.request("POST", PREFIX + "/commands", firstCollection, 200);
        assertThat(eventDate("replayed-collect-1")).isEqualTo(firstPaid.toString());
        assertThat(eventDate("replayed-receipt-1")).isEqualTo(firstPaid.toString());
        assertThat(collectedOn(0)).isEqualTo(first.toString());
        // Replayed again, it answers what it answered and writes nothing.
        Map<String, Long> afterFirst = harness.counts();
        assertThat(harness.request("POST", PREFIX + "/commands", firstCollection, 200)).isEqualTo(collected);
        assertThat(harness.counts()).isEqualTo(afterFirst);

        // Then the first month is closed: the account is behind it, so the close books its month and its provision.
        String closedFirst = close(firstMonthEnd);
        JsonNode atFirstMonthEnd = positionAt(firstMonthEnd, closedFirst);
        assertThat(atFirstMonthEnd.path("lossAllowanceMinor").asText()).isEqualTo(
                CreditAndFunding.generalProvision(new BigInteger(atFirstMonthEnd.path("amortizedCostMinor").asText())).toString());

        // A receipt of the closed month can no longer be replayed.
        ObjectNode late = receipt("replayed-late", firstPaid.plusDays(1), BigInteger.ONE);
        harness.issueHistory(late);
        Map<String, Long> beforeLate = harness.counts();
        assertThat(harness.request("POST", PREFIX + "/commands", late, 409).path("code").asText()).isEqualTo("PERIOD_CLOSED");
        assertThat(harness.counts()).isEqualTo(beforeLate);

        // The second month: half of the second cheque, paid the day it fell due, after the first month's close.
        replayReceipt("replayed-receipt-2", secondDue, part);
        replayCollection("replayed-collect-2", secondDue, "replayed-receipt-2", 1, part);
        assertThat(eventDate("replayed-collect-2")).isEqualTo(secondDue.toString());
        assertThat(collectedOn(1)).isEqualTo(part.toString());
        close(secondMonthEnd);

        JsonNode controls = harness.request("GET", PREFIX + "/controls?businessDate=" + harness.today + "&boundarySide=AFTER_EVENTS", null,
                200);
        assertThat(controls.path("balances")).isNotEmpty();
        for (JsonNode balance : controls.path("balances")) {
            assertThat(balance.path("differenceMinor").asText()).isEqualTo("0");
        }

        // Once the account takes an entry dated today, its history can no longer be replayed.
        harness.request("POST", PREFIX + "/commands", receipt("replayed-receipt-today", harness.today, BigInteger.ONE, "CURRENT"), 200);
        ObjectNode today = collect("replayed-collect-today", harness.today, "replayed-receipt-today", 1, BigInteger.ONE);
        today.put("executionMode", "CURRENT");
        today.putNull("executionAuthorization");
        harness.request("POST", PREFIX + "/commands", today, 200);
        replayReceipt("replayed-receipt-after", harness.today, BigInteger.ONE);
        ObjectNode after = collect("replayed-collect-after", harness.today, "replayed-receipt-after", 1, BigInteger.ONE);
        harness.issueHistory(after);
        Map<String, Long> beforeAfter = harness.counts();
        assertThat(harness.request("POST", PREFIX + "/commands", after, 409).path("code").asText()).isEqualTo("APPROVAL_SCOPE_CHANGED");
        assertThat(harness.counts()).isEqualTo(beforeAfter);
    }

    /** The purchase as it stood on its sale date, recorded now by a grant for that date. */
    private ObjectNode book(LocalDate sold, LocalDate firstDue, LocalDate secondDue) throws Exception {
        ObjectNode basis = harness.bookingCommands.get("account-1").path("basis").deepCopy();
        basis.put("settlementDate", sold.toString());
        List<LocalDate> due = List.of(firstDue, secondDue);
        assertThat(basis.path("cashflows")).hasSize(due.size());
        for (int index = 0; index < due.size(); index++) {
            ObjectNode flow = (ObjectNode) basis.path("cashflows").get(index);
            flow.put("receivableId", ID);
            flow.put("cashflowId", ID + "-" + index);
            flow.put("installmentId", ID + "-" + index);
            flow.put("dueDate", due.get(index).toString());
        }
        basis.set("acceptedAccountPrices", harness.json.value(List.of()));
        ObjectNode price = harness.json.object();
        for (String field : List.of("calculationVersion", "productPolicyCode", "schemaVersion", "policyRevisionId", "calculatorBuild")) {
            price.set(field, basis.get(field));
        }
        price.put("calculationType", "PRICE");
        price.put("basisHash", harness.json.hash(basis));
        price.set("basis", basis);
        JsonNode priced = harness.request("POST", PREFIX + "/calculate", price, 200).path("pricing").path("accounts").get(0);
        ObjectNode accepted = harness.json.object();
        for (String field : List.of("accountId", "grossPurchasePriceMinor", "adminFeeMinor", "netPurchaseCashMinor")) {
            accepted.set(field, priced.get(field));
        }
        basis.set("acceptedAccountPrices", harness.json.value(List.of(accepted)));
        ObjectNode book = harness.command("BOOK_HISTORICAL_PURCHASE", "replayed-book", ID, "RECEIVABLE");
        historical(book, sold);
        book.put("accountId", ID);
        book.put("dealId", DEAL);
        book.set("acquisition", harness.json.value(Map.of("id", "replayed-acquisition", "developerReferenceId", "developer",
                "sourceReferenceId", "replayed-record", "effectiveDate", sold.toString())));
        book.put("customerReferenceId", "replayed-customer");
        book.put("customerDisplayName", "Replayed Customer");
        book.set("basis", basis);
        book.put("basisHash", harness.json.hash(basis));
        book.set("approverIds", harness.json.value(List.of()));
        book.set("approvalEvidenceIds", harness.json.value(List.of()));
        book.set("acknowledgment", harness.json.value(Map.of("recordId", "replayed-record", "sourceHash", basis.path("sourceHash").asText(),
                "basisHash", harness.json.hash(basis), "actorId", "operator", "reason", "Recorded completed acquisition")));
        harness.issueHistory(book);
        return book;
    }

    /** Dates a command in the past and names the grant that will allow it on that day alone. */
    private void historical(ObjectNode command, LocalDate date) {
        command.put("executionMode", "RECONSTRUCTION");
        command.put("businessDate", date.toString());
        command.set("executionAuthorization", harness.json.value(Map.of("authorizationId", command.path("operationId").asText() + "-grant",
                "scopeHash", "0".repeat(64), "approvedBy", "1", "effectiveFrom", date.toString(), "effectiveThrough", date.toString())));
    }

    private ObjectNode receipt(String operation, LocalDate valueDate, BigInteger amount) {
        return receipt(operation, valueDate, amount, "RECONSTRUCTION");
    }

    /** A bank receipt for the deal, valued and dated the same day. */
    private ObjectNode receipt(String operation, LocalDate valueDate, BigInteger amount, String mode) {
        ObjectNode cash = harness.command("RECORD_CASH_MOVEMENT", operation, DEAL, "DEAL");
        if (mode.equals("RECONSTRUCTION")) {
            historical(cash, valueDate);
        }
        cash.set("source",
                harness.json.value(Map.of("bankSourceId", operation + "-bank", "bankAccountReference", "test-bank",
                        "verificationEvidenceId", "verified", "valueDate", valueDate.toString(), "currency", "EGP", "amountMinor",
                        amount.toString(), "direction", "INCOMING", "allocations",
                        List.of(Map.of("allocationId", operation + "-allocation", "kind", "RECEIPT_UNAPPLIED", "dealId", DEAL, "accountId",
                                ID, "beneficiaryReferenceId", "financier", "amountMinor", amount.toString())))));
        return cash;
    }

    private void replayReceipt(String operation, LocalDate valueDate, BigInteger amount) throws Exception {
        ObjectNode cash = receipt(operation, valueDate, amount);
        harness.issueHistory(cash);
        harness.request("POST", PREFIX + "/commands", cash, 200);
    }

    /** One cheque's collection from a receipt, dated the receipt's day, at the version the account stands at. */
    private ObjectNode collect(String operation, LocalDate date, String receipt, int cheque, BigInteger amount) throws Exception {
        ObjectNode collect = harness.command("COLLECT", operation, ID, "RECEIVABLE");
        historical(collect, date);
        collect.put("expectedVersion", harness.version(ID));
        collect.set("allocations",
                harness.json.value(List.of(Map.of("allocationId", operation + "-collected", "cashMovementId", receipt, "cashflowId",
                        ID + "-" + cheque, "installmentId", ID + "-" + cheque, "instrumentId", operation + "-cheque", "amountMinor",
                        amount.toString()))));
        return collect;
    }

    private JsonNode replayCollection(String operation, LocalDate date, String receipt, int cheque, BigInteger amount) throws Exception {
        ObjectNode collect = collect(operation, date, receipt, cheque, amount);
        harness.issueHistory(collect);
        return harness.request("POST", PREFIX + "/commands", collect, 200);
    }

    /** Closes the month that ends at the boundary, today, and answers the watermark it was prepared at. */
    private String close(LocalDate boundary) throws Exception {
        String period = boundary.minusDays(1).toString().substring(0, 7);
        ObjectNode prepare = closeCommand(boundary, period, "PREPARE");
        prepare.put("eventWatermark", harness.request("GET", PREFIX + "/capabilities", null, 200).path("currentEventWatermark").asText());
        JsonNode prepared = harness.request("POST", PREFIX + "/commands", prepare, 200);
        String watermark = prepared.path("eventWatermark").asText();
        // The replayed account is behind this month end, so the close books it.
        assertThat(Long.parseLong(harness.queryText(
                "select count(*) from m_mnzl_r_journal_line l join m_mnzl_r_account a "
                        + "on a.record_key=l.account_key where l.event_key=? and a.external_id=?",
                prepared.path("financialEventIds").get(0).asText(), ID))).isPositive();
        JsonNode frozen = harness.request("GET",
                PREFIX + "/controls?businessDate=" + boundary + "&boundarySide=BEFORE_EVENTS&eventWatermark=" + watermark, null, 200);
        for (JsonNode balance : frozen.path("balances")) {
            assertThat(balance.path("differenceMinor").asText()).isEqualTo("0");
        }
        ObjectNode finalize = closeCommand(boundary, period, "FINALIZE");
        finalize.put("eventWatermark", watermark);
        finalize.put("reconciliationId", "replayed-reconciliation-" + period);
        harness.request("POST", PREFIX + "/commands", finalize, 200);
        return watermark;
    }

    private ObjectNode closeCommand(LocalDate boundary, String period, String phase) {
        ObjectNode close = harness.command("CLOSE_PERIOD", "replayed-close-" + period + "-" + phase, period, "PERIOD");
        close.remove("scope");
        close.put("phase", phase);
        close.put("expectedVersion", phase.equals("PREPARE") ? "0" : "1");
        close.put("periodId", period);
        close.put("boundaryDate", boundary.toString());
        close.put("sourceCutoffHash", "0".repeat(64));
        close.set("forecastIds", harness.json.value(List.of()));
        return close;
    }

    private JsonNode positionAt(LocalDate boundary, String watermark) throws Exception {
        return harness.request("GET", PREFIX + "/accounts/" + ID + "/position?businessDate=" + boundary
                + "&boundarySide=BEFORE_EVENTS&eventWatermark=" + watermark, null, 200);
    }

    /** The date the event of an operation carries. */
    private String eventDate(String operation) throws Exception {
        return harness.queryText("select e.business_date from m_mnzl_r_event e join m_mnzl_r_command c on c.record_key=e.operation_key "
                + "where c.operation_id=?", operation);
    }

    private String collectedOn(int cheque) throws Exception {
        return harness.queryText("select collected_minor from m_mnzl_r_leg where cashflow_id=?", ID + "-" + cheque);
    }
}
