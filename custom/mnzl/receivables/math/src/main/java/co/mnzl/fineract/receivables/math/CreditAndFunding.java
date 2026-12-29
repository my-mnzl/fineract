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
package co.mnzl.fineract.receivables.math;

import static co.mnzl.fineract.receivables.math.ReceivablesMath.MC;
import static co.mnzl.fineract.receivables.math.ReceivablesMath.days;
import static co.mnzl.fineract.receivables.math.ReceivablesMath.major;
import static co.mnzl.fineract.receivables.math.ReceivablesMath.minor;
import static co.mnzl.fineract.receivables.math.ReceivablesMath.position;
import static co.mnzl.fineract.receivables.math.ReceivablesMath.require;

import co.mnzl.fineract.receivables.math.ReceivablesMath.Leg;
import co.mnzl.fineract.receivables.math.ReceivablesMath.Position;
import co.mnzl.fineract.receivables.math.ReceivablesMath.Segment;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.time.LocalDate;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The general provision the ledger books, forecast-driven impairment for calculations, and separate simple-interest
 * funding. No production forecast defaults.
 */
public final class CreditAndFunding {

    private CreditAndFunding() {}

    public enum Payer {
        BORROWER, DEVELOPER
    }

    public record Recovery(String cashflowId, Payer payer, LocalDate date, BigInteger amountMinor) {
    }

    public record Scenario(String id, BigDecimal weight, LocalDate defaultDate, List<Recovery> recoveries) {

        public Scenario {
            recoveries = List.copyOf(recoveries);
        }
    }

    public record Impairment(int stage, BigDecimal analyticalAllowance, BigInteger lossAllowanceMinor, BigDecimal expectedRecoveriesPv,
            Map<String, BigDecimal> lossByCashflow) {

        public Impairment {
            lossByCashflow = Map.copyOf(lossByCashflow);
        }
    }

    public record Stage3Unwind(BigInteger openingAllowanceMinor, BigInteger closingAllowanceMinor, BigInteger interestIncomeMinor,
            BigInteger scheduledEirIncomeMinor, BigInteger allowanceUnwindMinor) {
    }

    public record FundingInterval(LocalDate from, LocalDate to, BigInteger principalMinor, BigDecimal nominalRate) {
    }

    public record FundingAccrual(BigDecimal analyticalExpense, BigInteger expenseMinor, BigInteger capitalizedInterestMinor) {
    }

    /** Finance's general provision rate: the share of the not-yet-due value held against loss at every period close. */
    public static final BigDecimal GENERAL_PROVISION_RATE = new BigDecimal("0.01");

    /**
     * The provision an account carries at a period close: the rate of what its cheques not yet due are worth. A cheque
     * that has fallen due sits at face in the installment dues, which Finance does not provide for.
     */
    public static BigInteger generalProvision(Position position) {
        return generalProvision(position.amortizedCostMinor().subtract(position.pastDueMinor()));
    }

    /** The provision on a value: the rate of it, rounded to the piastre. */
    public static BigInteger generalProvision(BigInteger notYetDueValueMinor) {
        require(notYetDueValueMinor.signum() >= 0, "Invalid provisioned value");
        return minor(major(notYetDueValueMinor).multiply(GENERAL_PROVISION_RATE, MC));
    }

    /**
     * The part of a provision above what the account still carries. A provision cannot exceed the carrying amount, so a
     * collection or settlement that takes the account below the provision the last close set releases this much at
     * once; the next close sets the rest.
     */
    public static BigInteger provisionAbove(BigInteger allowanceMinor, BigInteger amortizedCostMinor) {
        require(allowanceMinor.signum() >= 0 && amortizedCostMinor.signum() >= 0, "Invalid provision");
        return allowanceMinor.subtract(amortizedCostMinor).max(BigInteger.ZERO);
    }

    public static int stage(int dpd, boolean significantIncrease, boolean qualitativeDefault) {
        require(dpd >= 0, "Negative DPD");
        return dpd >= 90 || qualitativeDefault ? 3 : dpd >= 30 || significantIncrease ? 2 : 1;
    }

    public static Impairment impairment(Position position, BigDecimal originalNetEir, int stage, List<Scenario> scenarios) {
        return impairment(ReceivablesMath.CALCULATION_VERSION, position.businessDate(), position, originalNetEir, stage, scenarios);
    }

    /** Forecast recoveries discount under the segment's pinned rule, anchored exactly as its position legs are. */
    public static Impairment impairment(Segment segment, Position position, int stage, List<Scenario> scenarios) {
        List<LocalDate> boundaries = segment.cashflows().stream().map(ReceivablesMath.Cashflow::dueDate).toList();
        return impairment(segment.calculationVersion(), ReceivablesMath.anchor(segment.startDate(), position.businessDate(), boundaries),
                position, segment.netEir().rate(), stage, scenarios);
    }

    /**
     * Recoveries discount to the measurement date under the given rule; the anchor is the segment start or the last
     * cheque date on or before that date (the measurement date itself for a standalone claim such as a lot).
     */
    public static Impairment impairment(String calculationVersion, LocalDate anchor, Position position, BigDecimal originalNetEir,
            int stage, List<Scenario> scenarios) {
        require(stage >= 1 && stage <= 3 && !scenarios.isEmpty(), "Current Credit forecast required");
        List<LocalDate> boundaries = position.legs().stream().map(l -> l.cashflow().dueDate()).toList();
        BigDecimal weights = BigDecimal.ZERO;
        HashSet<String> ids = new HashSet<>();
        Map<String, Leg> legs = new LinkedHashMap<>();
        position.legs().forEach(l -> legs.put(l.cashflow().cashflowId(), l));
        Map<String, BigDecimal> losses = new LinkedHashMap<>();
        BigDecimal expected = BigDecimal.ZERO;
        LocalDate date = position.businessDate();
        for (Scenario scenario : scenarios) {
            require(scenario.id() != null && ids.add(scenario.id()) && scenario.weight().signum() >= 0, "Invalid scenario");
            if (stage == 3 && scenario.weight().signum() > 0) {
                require(scenario.defaultDate() != null && !scenario.defaultDate().isAfter(date),
                        "Stage 3 forecast must be conditioned on observed default");
            }
            weights = weights.add(scenario.weight());
            Map<String, BigInteger> recovered = new LinkedHashMap<>();
            Map<String, BigDecimal> recoveriesPv = new LinkedHashMap<>();
            HashSet<String> sources = new HashSet<>();
            for (Recovery r : scenario.recoveries()) {
                require(legs.containsKey(r.cashflowId()) && r.payer() != null && r.amountMinor().signum() >= 0,
                        "Invalid recovery exposure");
                require(sources.add(r.cashflowId() + "/" + r.payer() + "/" + r.date()), "Duplicate recovery source/date");
                recovered.merge(r.cashflowId(), r.amountMinor(), BigInteger::add);
                recoveriesPv.merge(r.cashflowId(),
                        major(r.amountMinor()).divide(
                                ReceivablesMath.discount(calculationVersion, originalNetEir, anchor, date, r.date(), boundaries), MC),
                        (a, b) -> a.add(b, MC));
            }
            for (Leg leg : position.legs()) {
                String id = leg.cashflow().cashflowId();
                BigInteger recovery = recovered.getOrDefault(id, BigInteger.ZERO);
                require(recovery.compareTo(leg.outstandingMinor()) <= 0, "Recovery double counts/exceeds exposure");
                BigDecimal rp = recoveriesPv.getOrDefault(id, BigDecimal.ZERO);
                if (scenario.defaultDate() == null && leg.discountDays() > 0) {
                    require(recovery.equals(leg.outstandingMinor())
                            && rp.subtract(leg.netBasis()).abs().compareTo(new BigDecimal("1e-10")) <= 0,
                            "No-default forecast must reproduce contractual future cashflows");
                }
                expected = expected.add(rp.min(leg.netBasis()).multiply(scenario.weight(), MC), MC);
                boolean include = leg.discountDays() == 0 || stage != 1
                        || (scenario.defaultDate() != null && !scenario.defaultDate().isAfter(date.plusMonths(12)));
                if (include) {
                    losses.merge(id, leg.netBasis().subtract(rp, MC).max(BigDecimal.ZERO).multiply(scenario.weight(), MC),
                            (a, b) -> a.add(b, MC));
                }
            }
        }
        require(weights.compareTo(BigDecimal.ONE) == 0, "Scenario weights must sum exactly to one");
        BigDecimal allowance = losses.values().stream().reduce(BigDecimal.ZERO, (a, b) -> a.add(b, MC)).min(position.analyticalNetBasis());
        return new Impairment(stage, allowance, minor(allowance).min(position.amortizedCostMinor()), expected, losses);
    }

    /** Same forecast on both boundaries isolates time passage; changes to estimates are a separate impairment event. */
    public static Stage3Unwind stage3Unwind(Segment segment, LocalDate from, LocalDate to, Map<String, BigInteger> outstanding,
            List<Scenario> unchangedForecast) {
        days(from, to);
        Position opening = position(segment, from, outstanding);
        Position closing = position(segment, to, outstanding);
        Impairment a = impairment(segment, opening, 3, unchangedForecast);
        Impairment b = impairment(segment, closing, 3, unchangedForecast);
        BigInteger scheduled = closing.amortizedCostMinor().subtract(opening.amortizedCostMinor());
        BigInteger allowanceUnwind = a.lossAllowanceMinor().subtract(b.lossAllowanceMinor());
        return new Stage3Unwind(a.lossAllowanceMinor(), b.lossAllowanceMinor(), scheduled.add(allowanceUnwind), scheduled, allowanceUnwind);
    }

    /**
     * Non-overlapping intervals are split by actual principal/rate changes; posted expense is cumulative target
     * rounding.
     */
    public static FundingAccrual funding(List<FundingInterval> intervals) {
        BigDecimal expense = BigDecimal.ZERO;
        LocalDate previous = null;
        for (FundingInterval interval : intervals) {
            require(interval.principalMinor().signum() >= 0 && interval.nominalRate().signum() >= 0, "Invalid funding principal/rate");
            require(previous == null || !interval.from().isBefore(previous), "Overlapping funding intervals");
            expense = expense.add(major(interval.principalMinor()).multiply(interval.nominalRate(), MC)
                    .multiply(BigDecimal.valueOf(days(interval.from(), interval.to())), MC).divide(new BigDecimal("360"), MC), MC);
            previous = interval.to();
        }
        return new FundingAccrual(expense, minor(expense), BigInteger.ZERO);
    }

    /**
     * Disclosed report annualization: weightedAssetDays is sum(net earning assets * actual days), in major EGP days.
     */
    public static BigDecimal annualizedMargin(BigDecimal actualNetInterestIncome, BigDecimal weightedAssetDays, int annualizationDays) {
        require(weightedAssetDays.signum() > 0 && annualizationDays > 0, "Invalid margin denominator/convention");
        return actualNetInterestIncome.multiply(BigDecimal.valueOf(annualizationDays), MC).divide(weightedAssetDays, MC);
    }
}
