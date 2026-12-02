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

import java.time.LocalDate;
import java.util.HashMap;
import java.util.Set;
import org.apache.fineract.infrastructure.businessdate.domain.BusinessDateType;
import org.apache.fineract.infrastructure.core.domain.FineractPlatformTenant;
import org.apache.fineract.infrastructure.core.service.ThreadLocalContextUtil;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabase;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseBuilder;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseType;

/**
 * Job 17's loan selection run against a real (H2) database: which loans each query returns, with and without fixed-rate
 * products. Fixtures in {@code interest-recalculation-selection.sql}: 101 and 102 are product 1, 103 is product 2; 101
 * and 103 qualify only through the floating-repricing branch, 102 through the overdue branch.
 */
class MnzlFixedRateRecalculationSelectionTest {

    private EmbeddedDatabase database;
    private JdbcTemplate jdbcTemplate;

    @BeforeEach
    void setUp() {
        ThreadLocalContextUtil.setTenant(new FineractPlatformTenant(1L, "default", "Default Tenant", "UTC", null));
        HashMap<BusinessDateType, LocalDate> dates = new HashMap<>();
        dates.put(BusinessDateType.BUSINESS_DATE, LocalDate.of(2025, 6, 1));
        dates.put(BusinessDateType.COB_DATE, LocalDate.of(2025, 5, 31));
        ThreadLocalContextUtil.setBusinessDates(dates);
        database = new EmbeddedDatabaseBuilder().generateUniqueName(true).setType(EmbeddedDatabaseType.H2)
                .addScript("classpath:co/mnzl/fineract/custom/loan/schedule/interest-recalculation-selection.sql").build();
        jdbcTemplate = new JdbcTemplate(database);
    }

    @AfterEach
    void tearDown() {
        database.shutdown();
        ThreadLocalContextUtil.reset();
    }

    @Test
    void withoutFixedRateProductsEveryRepricedLoanIsSelected() {
        MnzlLoanReadPlatformServiceImpl service = MnzlLoanReadPlatformServiceImplTest.newService(jdbcTemplate,
                MnzlFixedRateProducts.none());

        assertThat(service.fetchLoansForInterestRecalculation()).containsExactlyInAnyOrder(101L, 102L, 103L);
        assertThat(service.fetchLoansForInterestRecalculation(10, 0L, ".%")).containsExactlyInAnyOrder(101L, 102L, 103L);
    }

    @Test
    void aListedProductLeavesTheRepricingBranchButKeepsItsOverdueRecalculation() {
        MnzlLoanReadPlatformServiceImpl service = MnzlLoanReadPlatformServiceImplTest.newService(jdbcTemplate,
                new MnzlFixedRateProducts(Set.of(1L)));

        assertThat(service.fetchLoansForInterestRecalculation()).containsExactlyInAnyOrder(102L, 103L);
        assertThat(service.fetchLoansForInterestRecalculation(10, 0L, ".%")).containsExactlyInAnyOrder(102L, 103L);
    }
}
