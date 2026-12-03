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
package org.apache.fineract.integrationtests.mnzl.api;

import com.google.gson.JsonObject;
import io.restassured.path.json.JsonPath;
import java.util.List;
import org.apache.fineract.client.util.JSON;
import org.apache.fineract.integrationtests.BaseLoanIntegrationTest;
import org.apache.fineract.integrationtests.common.Utils;
import org.junit.jupiter.api.Test;

public class MnzlFloatingProductRecalculationIT extends BaseLoanIntegrationTest {

    private static final String API = "/fineract-provider/api/v1/";

    @Test
    public void recalculationSettingsSurviveTurningRecalculationOffAndOn() {
        Integer floatingRateId = Utils.performServerPost(requestSpec, responseSpec, API + "floatingrates?" + Utils.TENANT_IDENTIFIER, """
                {
                  "name": "%s", "isActive": true, "dateFormat": "dd MMMM yyyy", "locale": "en",
                  "ratePeriods": [
                    {"fromDate": "01 January 2099", "interestRate": 10, "dateFormat": "dd MMMM yyyy", "locale": "en"}
                  ]
                }
                """.formatted(Utils.uniqueRandomStringGenerator("FLOATING_", 8)), "resourceId");
        Long productId = createFloatingProduct(floatingRateId);

        updateProduct(productId, "{\"isInterestRecalculationEnabled\": false}");
        updateProduct(productId, "{\"description\": \"changed while recalculation is off\"}");

        JsonPath product = getProduct(productId);
        assertThat(product.getBoolean("isLinkedToFloatingInterestRates")).isTrue();
        assertThat(product.getBoolean("isInterestRecalculationEnabled")).isFalse();
        assertThat(product.getString("description")).isEqualTo("changed while recalculation is off");

        updateProduct(productId, "{\"isInterestRecalculationEnabled\": true}");

        product = getProduct(productId);
        assertThat(product.getBoolean("isInterestRecalculationEnabled")).isTrue();
        assertThat(product.getInt("interestRecalculationData.recalculationRestFrequencyType.id")).isEqualTo(4);
        assertThat(product.getInt("interestRecalculationData.recalculationRestFrequencyInterval")).isEqualTo(1);
        assertThat(product.getInt("interestRecalculationData.recalculationRestFrequencyOnDay")).isEqualTo(15);
    }

    private Long createFloatingProduct(Integer floatingRateId) {
        JsonObject product = new JSON().getGson().toJsonTree(create4ICumulative()).getAsJsonObject();
        List.of("interestRatePerPeriod", "minInterestRatePerPeriod", "maxInterestRatePerPeriod", "interestRateFrequencyType")
                .forEach(product::remove);
        product.addProperty("isLinkedToFloatingInterestRates", true);
        product.addProperty("floatingRatesId", floatingRateId);
        product.addProperty("interestRateDifferential", 0);
        product.addProperty("minDifferentialLendingRate", 0);
        product.addProperty("defaultDifferentialLendingRate", 0);
        product.addProperty("maxDifferentialLendingRate", 10);
        product.addProperty("isFloatingInterestRateCalculationAllowed", true);
        product.addProperty("recalculationRestFrequencyType", 4);
        product.addProperty("recalculationRestFrequencyInterval", 1);
        product.addProperty("recalculationRestFrequencyOnDayType", 15);
        Integer productId = Utils.performServerPost(requestSpec, responseSpec, API + "loanproducts?" + Utils.TENANT_IDENTIFIER,
                product.toString(), "resourceId");
        return productId.longValue();
    }

    private void updateProduct(Long productId, String json) {
        Utils.performServerPut(requestSpec, responseSpec, API + "loanproducts/" + productId + "?" + Utils.TENANT_IDENTIFIER, json);
    }

    private JsonPath getProduct(Long productId) {
        return JsonPath
                .from(Utils.performServerGet(requestSpec, responseSpec, API + "loanproducts/" + productId + "?" + Utils.TENANT_IDENTIFIER));
    }
}
