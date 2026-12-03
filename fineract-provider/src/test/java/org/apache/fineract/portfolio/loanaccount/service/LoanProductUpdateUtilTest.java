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
package org.apache.fineract.portfolio.loanaccount.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.google.gson.JsonParser;
import java.util.HashMap;
import java.util.Map;
import org.apache.fineract.infrastructure.core.api.JsonCommand;
import org.apache.fineract.infrastructure.core.serialization.FromJsonHelper;
import org.apache.fineract.portfolio.loanaccount.loanschedule.domain.AprCalculator;
import org.apache.fineract.portfolio.loanproduct.domain.LoanProduct;
import org.apache.fineract.portfolio.loanproduct.domain.LoanProductInterestRecalculationDetails;
import org.apache.fineract.portfolio.loanproduct.domain.LoanProductRelatedDetail;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.Spy;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;

@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class LoanProductUpdateUtilTest {

    @Mock
    private LoanProductMinMaxConstraintsUpdateUtil minMaxConstraintsUpdateUtil;
    @Mock
    private LoanProductFloatingRatesUpdateUtil floatingRatesUpdateUtil;
    @Mock
    private LoanProductTrancheDetailsUpdateUtil trancheDetailsUpdateUtil;
    @Mock
    private LoanProductRelatedDetailUpdateUtil detailUpdateUtil;
    @Spy
    private LoanProductInterestRecalculationDetailsAssembler interestRecalculationDetailsAssembler;
    @Spy
    private LoanProductInterestRecalculationDetailsUpdateUtil interestRecalculationDetailsUpdateUtil;
    @InjectMocks
    private LoanProductUpdateUtil underTest;

    @Test
    void interestRecalculationDetailsSurviveTurningRecalculationOffAndOnForFloatingProduct() {
        LoanProductInterestRecalculationDetails details = new LoanProductInterestRecalculationDetails(0, 3, 2, 1, null, null, null, null,
                null, null, null, null, true, 1, false, false, false);
        LoanProduct product = floatingProduct();
        product.setProductInterestRecalculationDetails(details);

        update(product, "{\"isInterestRecalculationEnabled\": false}");

        assertThat(product.isInterestRecalculationEnabled()).isFalse();
        assertThat(product.getProductInterestRecalculationDetails()).isSameAs(details);

        update(product, "{\"locale\": \"en\", \"isInterestRecalculationEnabled\": true, \"rescheduleStrategyMethod\": 1}");

        assertThat(product.isInterestRecalculationEnabled()).isTrue();
        assertThat(product.getProductInterestRecalculationDetails()).isSameAs(details);
        assertThat(details.getRescheduleStrategyMethod()).isEqualTo(1);
        assertThat(details.getRestInterval()).isEqualTo(1);
        assertThat(details.isArrearsBasedOnOriginalSchedule()).isTrue();
    }

    @Test
    void turningRecalculationOffAndOnKeepsMonthlyDays() {
        LoanProductInterestRecalculationDetails details = new LoanProductInterestRecalculationDetails(1, 3, 4, 1, null, 15, null, 4, 1,
                null, 16, null, false, 1, false, false, false);
        LoanProduct product = floatingProduct();
        product.setProductInterestRecalculationDetails(details);

        update(product, "{\"isInterestRecalculationEnabled\": false}");
        update(product, "{\"isInterestRecalculationEnabled\": true}");

        assertThat(details.getRestFrequencyOnDay()).isEqualTo(15);
        assertThat(details.getCompoundingFrequencyOnDay()).isEqualTo(16);
    }

    @Test
    void turningRecalculationOnCreatesDetailsForProductThatHasNone() {
        LoanProduct product = floatingProduct();
        product.getLoanProductRelatedDetail().setInterestRecalculationEnabled(false);

        update(product, """
                {
                  "locale": "en",
                  "isInterestRecalculationEnabled": true,
                  "interestRecalculationCompoundingMethod": 0,
                  "rescheduleStrategyMethod": 1,
                  "recalculationRestFrequencyType": 1
                }
                """);

        assertThat(product.isInterestRecalculationEnabled()).isTrue();
        assertThat(product.getProductInterestRecalculationDetails().getRescheduleStrategyMethod()).isEqualTo(1);
    }

    private void update(LoanProduct product, String json) {
        JsonCommand command = JsonCommand.from(json, JsonParser.parseString(json), new FromJsonHelper(), null, 1L, null, null, null, null,
                null, null, null, null, null, null, null, null);
        when(detailUpdateUtil.updateLoanRepaymentSchedule(any(), any(), any())).thenAnswer(invocation -> {
            boolean enabled = command.booleanPrimitiveValueOfParameterNamed("isInterestRecalculationEnabled");
            product.getLoanProductRelatedDetail().setInterestRecalculationEnabled(enabled);
            return new HashMap<>(Map.of("isInterestRecalculationEnabled", enabled));
        });
        underTest.update(product, command, mock(AprCalculator.class), null);
    }

    private static LoanProduct floatingProduct() {
        LoanProductRelatedDetail detail = mock(LoanProductRelatedDetail.class, CALLS_REAL_METHODS);
        detail.setInterestRecalculationEnabled(true);
        LoanProduct product = new LoanProduct();
        product.setLoanProductRelatedDetail(detail);
        product.setLinkedToFloatingInterestRate(true);
        return product;
    }
}
