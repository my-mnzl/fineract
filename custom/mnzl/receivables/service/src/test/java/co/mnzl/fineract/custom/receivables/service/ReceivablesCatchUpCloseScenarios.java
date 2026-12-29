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
import co.mnzl.fineract.receivables.math.ReceivableEvents.AdjustmentLot;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.math.BigInteger;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Months closed late, one after another, on a book where one account has already moved on. A quiet account, untouched
 * since it was bought, gets each month's profit and provision in that month. An account with a cheque collected after a
 * month's end is left as it is by that month's close and taken up by the first close at or after its collection. The
 * book stays in balance at every boundary, what a developer owes on a rate change earns interest to the month's last
 * day, and a closed month still takes nothing dated before its end.
 */
final class ReceivablesCatchUpCloseScenarios {

    private static final String PREFIX = ReceivablesDatabaseIntegrationTest.PREFIX;
    private static final String QUIET = "catch-up-quiet";
    private static final String AHEAD = "catch-up-ahead";
    private static final String RESET = "catch-up-reset";
    private static final String LOT = "catch-up-rate:reset";

    private final ReceivablesDatabaseIntegrationTest harness;

    ReceivablesCatchUpCloseScenarios(ReceivablesDatabaseIntegrationTest harness) {
        this.harness = harness;
    }

    void verify() throws Exception {
        LocalDate bought = harness.today;
        harness.purchase(QUIET, "70000", "70000");
        harness.purchase(AHEAD, "50000", "50000");
        // Large enough that a day of interest on the rate difference is never lost to rounding, whatever the month.
        harness.purchase(RESET, "5000000", "5000000");

        // The first cheque of the second account is collected once it is due, a month end or more after the purchase.
        LocalDate collected = bought.plusDays(46);
        if (collected.getDayOfMonth() == 1) {
            collected = collected.plusDays(1);
        }
        harness.moveDate(collected);
        collectFirstCheque();
        raiseRate(bought.plusDays(90));
        String aheadVersion = harness.version(AHEAD);

        // Every month end since the purchase is still open, and the last of them falls after the collection.
        LocalDate lastBoundary = collected.withDayOfMonth(1).plusMonths(1);
        List<LocalDate> boundaries = new ArrayList<>();
        for (LocalDate boundary = bought.withDayOfMonth(1).plusMonths(1); !boundary.isAfter(lastBoundary); boundary = boundary
                .plusMonths(1)) {
            boundaries.add(boundary);
        }
        assertThat(boundaries).hasSizeGreaterThanOrEqualTo(2);
        harness.moveDate(lastBoundary.plusDays(1));

        BigInteger quietBefore = BigInteger.ZERO;
        String lastClose = null;
        for (LocalDate boundary : boundaries) {
            JsonNode prepared = harness.request("POST", PREFIX + "/commands", close(boundary, "PREPARE", null), 200);
            String watermark = prepared.path("eventWatermark").asText();
            String event = prepared.path("financialEventIds").get(0).asText();
            lastClose = event;

            // The quiet account's month is booked by this close up to the month's last day, not a day further: its
            // income to date is exactly what it has gained by then. It carries one percent of what its cheques not
            // yet due are worth that day.
            assertThat(linesFor(event, QUIET)).isPositive();
            JsonNode quiet = positionAt(QUIET, boundary, watermark);
            JsonNode quietAtMonthEnd = atMonthEnd(QUIET, boundary);
            BigInteger worth = new BigInteger(quietAtMonthEnd.path("amortizedCostMinor").asText());
            assertThat(worth).isGreaterThan(quietBefore);
            assertThat(bookedWorth(QUIET)).isEqualTo(worth);
            assertThat(quiet.path("lossAllowanceMinor").asText())
                    .isEqualTo(CreditAndFunding.generalProvision(notYetDueValue(quietAtMonthEnd)).toString());
            quietBefore = worth;

            JsonNode ahead = positionAt(AHEAD, boundary, watermark);
            if (boundary.isBefore(collected)) {
                // Its cheque was collected after this month end: the close books nothing for it and leaves it as it
                // was.
                assertThat(linesFor(event, AHEAD)).isZero();
                assertThat(harness.version(AHEAD)).isEqualTo(aheadVersion);
                assertThat(ahead.path("lossAllowanceMinor").asText()).isEqualTo("0");
            } else {
                // The first close at or after the collection takes it up again, and sets its provision.
                assertThat(linesFor(event, AHEAD)).isPositive();
                assertThat(harness.version(AHEAD)).isNotEqualTo(aheadVersion);
                assertThat(ahead.path("lossAllowanceMinor").asText())
                        .isEqualTo(CreditAndFunding.generalProvision(notYetDueValue(atMonthEnd(AHEAD, boundary))).toString());
            }

            JsonNode frozen = harness.request("GET",
                    PREFIX + "/controls?businessDate=" + boundary + "&boundarySide=BEFORE_EVENTS&eventWatermark=" + watermark, null, 200);
            assertThat(frozen.path("balances")).isNotEmpty();
            for (JsonNode balance : frozen.path("balances")) {
                assertThat(balance.path("differenceMinor").asText()).isEqualTo("0");
            }
            harness.request("POST", PREFIX + "/commands", close(boundary, "FINALIZE", watermark), 200);
        }

        // A month before the ones now closed can no longer be closed: its entries would be dated in closed months.
        LocalDate earlier = boundaries.getFirst().minusYears(1);
        assertThat(harness.request("POST", PREFIX + "/commands", close(earlier, "PREPARE", null), 409).path("code").asText())
                .isEqualTo("PERIOD_CLOSED");

        // And a closed month still takes nothing dated before its end.
        ObjectNode late = harness.receiptCommand("catch-up-late-receipt", QUIET, "1");
        late.put("businessDate", lastBoundary.minusDays(1).toString());
        Map<String, Long> counts = harness.counts();
        assertThat(harness.request("POST", PREFIX + "/commands", late, 409).path("code").asText()).isEqualTo("PERIOD_CLOSED");
        assertThat(harness.counts()).isEqualTo(counts);

        theDeveloperLotEarnsEachDayOnce(lastClose, lastBoundary, bought.plusDays(90));

        JsonNode controls = harness.request("GET", PREFIX + "/controls?businessDate=" + harness.today + "&boundarySide=AFTER_EVENTS", null,
                200);
        for (JsonNode balance : controls.path("balances")) {
            assertThat(balance.path("differenceMinor").asText()).isEqualTo("0");
        }
    }

    /** The rate goes up, and the developer owes the difference when the next cheque falls due, after the last close. */
    private void raiseRate(LocalDate nextChequeDue) throws Exception {
        ObjectNode reset = harness.command("RESET_RATE", "catch-up-rate", RESET, "RECEIVABLE");
        reset.put("expectedVersion", harness.version(RESET));
        reset.put("corridorObservationId", "catch-up-rate");
        reset.put("corridorRate", "0.30");
        reset.put("spread", "0");
        reset.put("developerAdjustmentDueDate", nextChequeDue.toString());
        harness.request("POST", PREFIX + "/commands", reset, 200);
    }

    /**
     * The close books the developer's interest up to the month's last day. The day after it belongs to the next month:
     * the settlement books it with the days that follow, once, and nothing is left owing.
     */
    private void theDeveloperLotEarnsEachDayOnce(String lastClose, LocalDate boundary, LocalDate due) throws Exception {
        AdjustmentLot lot = harness.json.convert(
                harness.json.read(harness.queryText("select snapshot_json from m_mnzl_r_developer_lot where lot_id=?", LOT)),
                AdjustmentLot.class);
        assertThat(lot.dueDate()).isEqualTo(due).isAfter(boundary);
        BigInteger atMonthEnd = lot.balanceMinor(boundary.minusDays(1));
        assertThat(atMonthEnd).isLessThan(lot.balanceMinor(boundary));
        assertThat(lotInterest(lastClose)).isEqualTo(atMonthEnd.subtract(lot.principalMinor()));

        harness.moveDate(due);
        BigInteger owed = lot.balanceMinor(due);
        harness.recordReceipt("catch-up-lot-cash", RESET, owed.toString());
        ObjectNode settle = harness.command("SETTLE_DEVELOPER_ADJUSTMENT", "catch-up-lot-settle", RESET, "RECEIVABLE");
        settle.put("expectedVersion", harness.version(RESET));
        settle.put("method", "CASH");
        settle.put("cashMovementId", "catch-up-lot-cash");
        settle.set("lots", harness.json.value(List.of(Map.of("lotId", LOT, "amountMinor", owed.toString()))));
        String settled = harness.request("POST", PREFIX + "/commands", settle, 200).path("financialEventIds").get(0).asText();
        assertThat(lotInterest(settled)).isEqualTo(owed.subtract(atMonthEnd));
        assertThat(harness.queryText("select settled_minor from m_mnzl_r_developer_lot where lot_id=?", LOT)).isEqualTo(owed.toString());
    }

    /** The interest an event booked on what the developer owes. */
    private BigInteger lotInterest(String event) throws Exception {
        return new BigInteger(harness.queryText("select l.amount_minor from m_mnzl_r_journal_line l join m_mnzl_r_account a "
                + "on a.record_key=l.account_key where l.event_key=? and a.external_id=? and l.semantic_account='developerReceivable' "
                + "and l.component='UNWIND' and l.side='DEBIT'", event, RESET));
    }

    private void collectFirstCheque() throws Exception {
        harness.recordReceipt("catch-up-receipt", AHEAD, "50000");
        ObjectNode collect = harness.command("COLLECT", "catch-up-collect", AHEAD, "RECEIVABLE");
        collect.put("expectedVersion", harness.version(AHEAD));
        ObjectNode allocation = harness.json.object();
        allocation.put("allocationId", "catch-up-collected");
        allocation.put("cashMovementId", "catch-up-receipt");
        allocation.put("cashflowId", AHEAD + "-0");
        allocation.put("installmentId", AHEAD + "-0");
        allocation.put("instrumentId", "catch-up-cheque");
        allocation.put("amountMinor", "50000");
        collect.set("allocations", harness.json.value(List.of(allocation)));
        harness.request("POST", PREFIX + "/commands", collect, 200);
    }

    /** One command of a month's close: PREPARE at the book's watermark, FINALIZE at the prepare's own. */
    private ObjectNode close(LocalDate boundary, String phase, String preparedWatermark) throws Exception {
        String period = boundary.minusDays(1).toString().substring(0, 7);
        boolean prepare = phase.equals("PREPARE");
        ObjectNode close = harness.command("CLOSE_PERIOD", "catch-up-close-" + period + "-" + phase, period, "PERIOD");
        close.remove("scope");
        close.put("phase", phase);
        close.put("expectedVersion", prepare ? "0" : "1");
        close.put("periodId", period);
        close.put("boundaryDate", boundary.toString());
        close.put("eventWatermark",
                prepare ? harness.request("GET", PREFIX + "/capabilities", null, 200).path("currentEventWatermark").asText()
                        : preparedWatermark);
        close.put("sourceCutoffHash", "0".repeat(64));
        close.set("forecastIds", harness.json.value(List.of()));
        if (!prepare) {
            close.put("reconciliationId", "catch-up-reconciliation-" + period);
        }
        return close;
    }

    /** The account as it stood at a month's end, by the events up to the close. */
    private JsonNode positionAt(String account, LocalDate boundary, String watermark) throws Exception {
        return harness.request("GET", PREFIX + "/accounts/" + account + "/position?businessDate=" + boundary
                + "&boundarySide=BEFORE_EVENTS&eventWatermark=" + watermark, null, 200);
    }

    /** What the account was worth when the month's last day ended. */
    private JsonNode atMonthEnd(String account, LocalDate boundary) throws Exception {
        return harness.request("GET",
                PREFIX + "/accounts/" + account + "/position?businessDate=" + boundary.minusDays(1) + "&boundarySide=AFTER_EVENTS", null,
                200);
    }

    /** What the ledger itself says an account is worth: its last booked amortized cost. */
    private BigInteger bookedWorth(String account) throws Exception {
        return new BigInteger(harness.queryText("select net_minor from m_mnzl_r_account where external_id=?", account));
    }

    /** What the cheques not yet due are worth: the general provision's base. */
    static BigInteger notYetDueValue(JsonNode position) {
        return new BigInteger(position.path("amortizedCostMinor").asText())
                .subtract(new BigInteger(position.path("pastDueMinor").asText()));
    }

    /** How many journal lines an event booked for an account. */
    private long linesFor(String event, String account) throws Exception {
        return Long.parseLong(harness.queryText("select count(*) from m_mnzl_r_journal_line l join m_mnzl_r_account a "
                + "on a.record_key=l.account_key where l.event_key=? and a.external_id=?", event, account));
    }
}
