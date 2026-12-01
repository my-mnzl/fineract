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
package co.mnzl.fineract.custom.loan.schedule;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Set;
import org.apache.fineract.infrastructure.businessdate.domain.BusinessDateType;
import org.apache.fineract.infrastructure.configuration.domain.ConfigurationDomainService;
import org.apache.fineract.infrastructure.core.domain.FineractPlatformTenant;
import org.apache.fineract.infrastructure.core.service.ThreadLocalContextUtil;
import org.apache.fineract.organisation.holiday.domain.HolidayRepository;
import org.apache.fineract.organisation.monetary.domain.ApplicationCurrencyRepositoryWrapper;
import org.apache.fineract.organisation.workingdays.domain.WorkingDaysRepositoryWrapper;
import org.apache.fineract.portfolio.calendar.domain.CalendarInstanceRepository;
import org.apache.fineract.portfolio.calendar.service.CalendarReadPlatformService;
import org.apache.fineract.portfolio.floatingrates.data.FloatingRateDTO;
import org.apache.fineract.portfolio.floatingrates.data.FloatingRateData;
import org.apache.fineract.portfolio.floatingrates.domain.FloatingRate;
import org.apache.fineract.portfolio.floatingrates.domain.FloatingRatePeriod;
import org.apache.fineract.portfolio.floatingrates.service.FloatingRatesReadPlatformService;
import org.apache.fineract.portfolio.loanaccount.data.LoanTermVariationsData;
import org.apache.fineract.portfolio.loanaccount.domain.Loan;
import org.apache.fineract.portfolio.loanaccount.loanschedule.domain.LoanScheduleGeneratorFactory;
import org.apache.fineract.portfolio.loanaccount.mapper.LoanTermVariationsMapper;
import org.apache.fineract.portfolio.loanproduct.domain.LoanProduct;
import org.apache.fineract.portfolio.loanproduct.domain.LoanProductFloatingRates;
import org.apache.fineract.portfolio.note.domain.NoteRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * The rate a schedule rebuild starts from, and the interest-rate variations it applies, for MNZL's auto (fixed) and HEL
 * (floating) products when the base has a period that starts after the loan's disbursement. Runs the real chain a
 * rebuild uses: {@link MnzlLoanUtilService#constructFloatingRateDTO} → {@code FloatingRate.fetchInterestRates} →
 * {@link LoanTermVariationsMapper} with {@link MnzlLoanTermVariationsEnricher}.
 * <p>
 * Rates and dates are the lab's MNZL-1333 auto run: base 26% from 12 Feb 2026, a new 27% period from 16 Jan 2027, loan
 * 23319 (auto, differential -4, disbursed 14 Oct 2026).
 */
class MnzlFixedRateProductsTest {

    private static final long AUTO_PRODUCT_ID = 1L;
    private static final long HEL_PRODUCT_ID = 2L;
    private static final LocalDate BASE_26_FROM = LocalDate.of(2026, 2, 12);
    private static final LocalDate BASE_27_FROM = LocalDate.of(2027, 1, 16);
    private static final LocalDate AUTO_DISBURSED_ON = LocalDate.of(2026, 10, 14);
    private static final LocalDate BEFORE_PERIOD = LocalDate.of(2027, 1, 14);
    private static final LocalDate AFTER_PERIOD = LocalDate.of(2027, 2, 2);

    @AfterEach
    void tearDown() {
        ThreadLocalContextUtil.reset();
    }

    @Test
    void fixedRateLoanKeepsItsRateAndVariationsAcrossARebuildOnceALaterPeriodStarts() {
        MnzlFixedRateProducts fixed = new MnzlFixedRateProducts(Set.of(AUTO_PRODUCT_ID));

        Rebuild before = rebuild(fixed, AUTO_PRODUCT_ID, AUTO_DISBURSED_ON, "-4", "22", BEFORE_PERIOD);
        Rebuild after = rebuild(fixed, AUTO_PRODUCT_ID, AUTO_DISBURSED_ON, "-4", "22", AFTER_PERIOD);

        assertThat(after.dto().isFloatingInterestRate()).isFalse();
        assertThat(after.startingRate()).isEqualByComparingTo("22");
        assertThat(after.rateVariations()).containsExactly("2026-02-12=22");
        assertThat(after).isEqualTo(before);
    }

    @Test
    void helFloatingLoanStillTakesTheLaterPeriod() {
        MnzlFixedRateProducts fixed = new MnzlFixedRateProducts(Set.of(AUTO_PRODUCT_ID));

        Rebuild before = rebuild(fixed, HEL_PRODUCT_ID, AUTO_DISBURSED_ON, "1", "27", BEFORE_PERIOD);
        Rebuild after = rebuild(fixed, HEL_PRODUCT_ID, AUTO_DISBURSED_ON, "1", "27", AFTER_PERIOD);

        assertThat(before.startingRate()).isEqualByComparingTo("27");
        assertThat(after.dto().isFloatingInterestRate()).isTrue();
        assertThat(after.startingRate()).isEqualByComparingTo("28");
        assertThat(after.rateVariations()).containsExactly("2026-02-12=27", "2027-01-16=28");
    }

    @Test
    void fixedRateLoanDisbursedAfterThePeriodStartsTakesTheNewBasePlusItsDifferential() {
        MnzlFixedRateProducts fixed = new MnzlFixedRateProducts(Set.of(AUTO_PRODUCT_ID));
        LocalDate disbursedOn = LocalDate.of(2027, 2, 5);
        LocalDate later = LocalDate.of(2027, 4, 2);

        Rebuild atZero = rebuild(fixed, AUTO_PRODUCT_ID, disbursedOn, "0", "27", later);
        Rebuild atPlusOne = rebuild(fixed, AUTO_PRODUCT_ID, disbursedOn, "1", "28", later);

        assertThat(atZero.startingRate()).isEqualByComparingTo("27");
        assertThat(atZero.rateVariations()).containsExactly("2027-01-16=27");
        assertThat(atPlusOne.startingRate()).isEqualByComparingTo("28");
        assertThat(atPlusOne.rateVariations()).containsExactly("2027-01-16=28");
    }

    @Test
    void fixedRateLoanDisbursedOnThePeriodStartTakesTheNewBase() {
        MnzlFixedRateProducts fixed = new MnzlFixedRateProducts(Set.of(AUTO_PRODUCT_ID));

        Rebuild onStartDay = rebuild(fixed, AUTO_PRODUCT_ID, BASE_27_FROM, "0", "27", BASE_27_FROM);
        Rebuild later = rebuild(fixed, AUTO_PRODUCT_ID, BASE_27_FROM, "0", "27", AFTER_PERIOD);

        assertThat(onStartDay.startingRate()).isEqualByComparingTo("27");
        assertThat(later.startingRate()).isEqualByComparingTo("27");
        assertThat(later.rateVariations()).containsExactly("2027-01-16=27");
    }

    @Test
    void toggleOffKeepsTodaysBehaviourForTheSameProduct() {
        Rebuild after = rebuild(MnzlFixedRateProducts.none(), AUTO_PRODUCT_ID, AUTO_DISBURSED_ON, "-4", "22", AFTER_PERIOD);

        // Today's behaviour, which re-prices 23319 at 27 - 4 = 23% from its disbursement on the next rebuild.
        assertThat(after.dto().isFloatingInterestRate()).isTrue();
        assertThat(after.startingRate()).isEqualByComparingTo("23");
        assertThat(after.rateVariations()).containsExactly("2026-02-12=22", "2027-01-16=23");
    }

    @Test
    void productMatchingIsByIdAndToleratesNulls() {
        MnzlFixedRateProducts fixed = new MnzlFixedRateProducts(Set.of(AUTO_PRODUCT_ID));
        LoanProduct auto = mock(LoanProduct.class);
        when(auto.getId()).thenReturn(AUTO_PRODUCT_ID);
        LoanProduct hel = mock(LoanProduct.class);
        when(hel.getId()).thenReturn(HEL_PRODUCT_ID);

        assertThat(fixed.isFixedAtDisbursement(auto)).isTrue();
        assertThat(fixed.isFixedAtDisbursement(hel)).isFalse();
        assertThat(fixed.isFixedAtDisbursement(null)).isFalse();
        assertThat(new MnzlFixedRateProducts(null).productIds()).isEmpty();
        assertThat(MnzlFixedRateProducts.none().isFixedAtDisbursement(auto)).isFalse();
    }

    private record Rebuild(FloatingRateDTO dto, BigDecimal startingRate, List<String> rateVariations) {

        @Override
        public boolean equals(Object o) {
            return o instanceof Rebuild r && dto.isFloatingInterestRate() == r.dto.isFloatingInterestRate()
                    && startingRate.compareTo(r.startingRate) == 0 && rateVariations.equals(r.rateVariations);
        }

        @Override
        public int hashCode() {
            return rateVariations.hashCode();
        }
    }

    private Rebuild rebuild(MnzlFixedRateProducts fixed, long productId, LocalDate disbursedOn, String differential, String nominalRate,
            LocalDate businessDate) {
        businessDate(businessDate);
        LoanProduct product = mock(LoanProduct.class);
        when(product.getId()).thenReturn(productId);
        when(product.isLinkedToFloatingInterestRate()).thenReturn(true);
        FloatingRate base = new FloatingRate("Base", false, true,
                List.of(new FloatingRatePeriod(BASE_26_FROM, new BigDecimal("26"), false, true),
                        new FloatingRatePeriod(BASE_27_FROM, new BigDecimal("27"), false, true)));
        LoanProductFloatingRates productRates = new LoanProductFloatingRates(base, product, BigDecimal.ZERO, new BigDecimal("-5"),
                new BigDecimal("5"), BigDecimal.ZERO, false);
        when(product.fetchInterestRates(any())).thenAnswer(inv -> productRates.fetchInterestRates(inv.getArgument(0)));

        Loan loan = mock(Loan.class);
        when(loan.loanProduct()).thenReturn(product);
        when(loan.getLoanProduct()).thenReturn(product);
        when(loan.getInterestRateDifferential()).thenReturn(new BigDecimal(differential));
        when(loan.getDisbursementDate()).thenReturn(disbursedOn);
        when(loan.getLoanTermVariations()).thenReturn(new ArrayList<>());

        FloatingRateDTO dto = utilService(fixed).exposedConstructFloatingRateDTO(loan);
        List<LoanTermVariationsData> variations = new ArrayList<>();
        BigDecimal rate = new LoanTermVariationsMapper(List.of(new MnzlLoanTermVariationsEnricher())).constructLoanTermVariations(dto,
                new BigDecimal(nominalRate), variations, loan);
        List<String> rateVariations = variations.stream().filter(v -> v.getTermVariationType().isInterestRateVariation())
                .map(v -> v.getTermVariationApplicableFrom() + "=" + v.getDecimalValue().stripTrailingZeros().toPlainString()).toList();
        return new Rebuild(dto, rate, rateVariations);
    }

    private static void businessDate(LocalDate date) {
        ThreadLocalContextUtil.setTenant(new FineractPlatformTenant(1L, "default", "Default Tenant", "Africa/Cairo", null));
        HashMap<BusinessDateType, LocalDate> dates = new HashMap<>();
        dates.put(BusinessDateType.BUSINESS_DATE, date);
        dates.put(BusinessDateType.COB_DATE, date.minusDays(1));
        ThreadLocalContextUtil.setBusinessDates(dates);
    }

    private TestableUtilService utilService(MnzlFixedRateProducts fixed) {
        FloatingRatesReadPlatformService rates = mock(FloatingRatesReadPlatformService.class);
        FloatingRateData noBaseLendingRate = mock(FloatingRateData.class);
        when(noBaseLendingRate.getRatePeriods()).thenReturn(List.of());
        when(rates.retrieveBaseLendingRate()).thenReturn(noBaseLendingRate);
        return new TestableUtilService(rates, fixed);
    }

    private static final class TestableUtilService extends MnzlLoanUtilService {

        TestableUtilService(FloatingRatesReadPlatformService rates, MnzlFixedRateProducts fixed) {
            super(mock(ApplicationCurrencyRepositoryWrapper.class), mock(CalendarInstanceRepository.class),
                    mock(ConfigurationDomainService.class), mock(HolidayRepository.class), mock(WorkingDaysRepositoryWrapper.class),
                    mock(LoanScheduleGeneratorFactory.class), rates, mock(CalendarReadPlatformService.class), mock(NoteRepository.class),
                    fixed);
        }

        FloatingRateDTO exposedConstructFloatingRateDTO(Loan loan) {
            return constructFloatingRateDTO(loan);
        }
    }
}
