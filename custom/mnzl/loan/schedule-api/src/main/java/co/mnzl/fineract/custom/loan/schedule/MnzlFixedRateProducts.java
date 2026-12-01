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

import java.util.Collection;
import java.util.Set;
import org.apache.fineract.portfolio.loanproduct.domain.LoanProduct;

/**
 * Loan products whose loans keep the floating base rate in force on their disbursement date for life (MNZL's auto
 * loans: fixed interest, installments printed on post-dated cheques). A base-rate period that starts after a loan's
 * disbursement prices new loans of the product but never re-prices an existing one, whatever rebuilds its schedule
 * (repayments, reschedules, the interest recalculation job).
 * <p>
 * Registered by {@link MnzlLoanScheduleApiConfiguration} only when {@value #ENABLED_PROPERTY} is true; the products are
 * listed by Fineract loan product id in {@value #PRODUCT_IDS_PROPERTY}. Without the bean every floating-linked product
 * follows every later period, as before.
 */
public final class MnzlFixedRateProducts {

    public static final String ENABLED_PROPERTY = "mnzl.loan.schedule.fixed-rate-products.enabled";
    public static final String PRODUCT_IDS_PROPERTY = "mnzl.loan.schedule.fixed-rate-products.product-ids";

    private static final MnzlFixedRateProducts NONE = new MnzlFixedRateProducts(Set.of());

    private final Set<Long> productIds;

    public MnzlFixedRateProducts(final Collection<Long> productIds) {
        this.productIds = productIds == null ? Set.of() : Set.copyOf(productIds);
    }

    /** No product is fixed: the behaviour with the toggle off. */
    public static MnzlFixedRateProducts none() {
        return NONE;
    }

    public boolean isFixedAtDisbursement(final LoanProduct product) {
        return product != null && product.getId() != null && productIds.contains(product.getId());
    }

    public Set<Long> productIds() {
        return productIds;
    }
}
