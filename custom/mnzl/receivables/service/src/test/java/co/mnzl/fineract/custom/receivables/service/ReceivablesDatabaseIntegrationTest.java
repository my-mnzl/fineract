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
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.time.Duration;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.apache.fineract.infrastructure.core.boot.FineractWebApplicationConfiguration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.annotation.ComponentScan;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.testcontainers.containers.JdbcDatabaseContainer;
import org.testcontainers.containers.MariaDBContainer;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.containers.PostgreSQLContainer;

/**
 * Isolated real database and full native application. Evidence is written only after all accounting assertions pass.
 */
@EnabledIfEnvironmentVariable(named = "RECEIVABLES_TEST_DATABASE", matches = "mariadb|mysql|postgresql")
class ReceivablesDatabaseIntegrationTest {

    @Configuration
    @Import(FineractWebApplicationConfiguration.class)
    @ComponentScan({ "co.mnzl.fineract.custom.loan", "co.mnzl.fineract.custom.receivables" })
    static class Application {}

    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(30)).build();
    final ReceivablesJson json = new ReceivablesJson();
    private String base;
    private String tenantUrl;
    private String storeUrl;
    private String activeTenant = "default";
    String authentication = "mifos:password";
    private String databaseUser;
    private String databasePassword;
    private long ordinaryProductId;
    private long helPaymentTypeId;
    final Map<String, ObjectNode> bookingCommands = new LinkedHashMap<>();
    final Map<String, Long> accounts = new LinkedHashMap<>();
    private final LocalDate startDate = LocalDate.now(ZoneOffset.UTC);
    LocalDate today = startDate;
    static final String PREFIX = "/mnzl/receivables";

    ReceivablesDatabaseIntegrationTest() throws Exception {}

    @Test
    void nativeTransactionsJournalsAndOutboxAreAtomicOnSupportedDatabase() throws Exception {
        // Docker 29 no longer serves the obsolete API default used by the pinned docker-java version.
        System.setProperty("api.version", System.getProperty("api.version", "1.44"));
        Files.deleteIfExists(Path.of("build/receivables-database-evidence.json"));
        String database = System.getenv("RECEIVABLES_TEST_DATABASE");
        try (JdbcDatabaseContainer<?> container = container(database)) {
            container.start();
            storeUrl = container.getJdbcUrl();
            tenantUrl = container.getJdbcUrl().replace("/fineract_tenants", "/fineract_default");
            databaseUser = container.getUsername();
            databasePassword = container.getPassword();
            try (var connection = DriverManager.getConnection(container.getJdbcUrl(), container.getUsername(), container.getPassword());
                    var statement = connection.createStatement()) {
                statement.executeUpdate("CREATE DATABASE fineract_default");
            }
            List<String> args = new ArrayList<>(List.of("--server.port=0", "--server.ssl.enabled=false", "--spring.main.banner-mode=off",
                    "--spring.datasource.hikari.jdbcUrl=" + container.getJdbcUrl(),
                    "--spring.datasource.hikari.driverClassName=" + container.getDriverClassName(),
                    "--spring.datasource.hikari.username=" + container.getUsername(),
                    "--spring.datasource.hikari.password=" + container.getPassword(), "--spring.datasource.hikari.minimumIdle=1",
                    "--spring.datasource.hikari.maximumPoolSize=3", "--fineract.tenant.host=" + container.getHost(),
                    "--fineract.tenant.port=" + container.getFirstMappedPort(), "--fineract.tenant.username=" + container.getUsername(),
                    "--fineract.tenant.password=" + container.getPassword(), "--fineract.tenant.name=fineract_default",
                    "--fineract.tenant.timezone=UTC", "--fineract.mode.batch-worker-enabled=false",
                    "--fineract.mode.batch-manager-enabled=false", "--fineract.job.loan-cob-enabled=false",
                    "--spring.quartz.auto-startup=false", "--fineract.events.external.enabled=false", "--logging.level.root=WARN"));
            try (var application = new SpringApplicationBuilder(Application.class).run(args.toArray(String[]::new))) {
                base = "http://127.0.0.1:" + application.getEnvironment().getProperty("local.server.port") + "/fineract-provider/api/v1";
                JsonNode currencies = request("GET", "/currencies", null, 200);
                assertThat(currencies.path("selectedCurrencyOptions").isArray()).isTrue();
                setupProductAndControls();
                JsonNode purchase = purchase("account-1");
                assertThat(purchase.path("nativeTransactionIds").size()).isEqualTo(1);
                verifyPurchaseAndIdempotency(purchase);
                new ReceivablesBookKeyScenarios(this).verify(purchase);
                verifyRollback(database);
                boolean ordinaryPassed = ordinaryRegression();
                verifyServicingAndClose();
                new ReceivablesCommandDatabaseScenarios(this).verify();
                // Runs while mapping-1 is still active; the configuration scenarios retire it at the end.
                new ReceivablesSimpleAccretionScenarios(this).verify();
                new ReceivablesHistoricalAuthorizationScenarios(this).verify(database);
                new ReceivablesOfficeClosureScenarios(this,
                        application.getBean(org.apache.fineract.organisation.office.domain.OfficeRepository.class)).verify();
                new ReceivablesPeriodProofScenarios(this).verify();
                new ReceivablesHistoricalPurchaseScenarios(this).verify();
                new ReceivablesAcquisitionScenarios(this).verify();
                // From here the date moves on and months are closed; nothing after a close is dated before it.
                new ReceivablesCashReversalScenarios(this).verify();
                new ReceivablesCatchUpCloseScenarios(this).verify();
                new ReceivablesConfigurationScenarios(this).verify();
                verifyTenantIsolation(application);
                boolean journalsMatched = queryLong(
                        "select count(*) from m_mnzl_r_journal_line l join acc_gl_journal_entry j on j.id=l.native_journal_id where l.native_gl_id<>j.account_id or cast(l.amount_minor as decimal(19,0))<>j.amount*100") == 0;
                assertThat(journalsMatched).isTrue();
                assertThat(queryLong("select count(*) from m_mnzl_r_event where delivered_at is null")).isGreaterThanOrEqualTo(4);
                ObjectNode evidence = json.object();
                evidence.put("database", database);
                evidence.put("nativeJournalReadbackMatched", journalsMatched);
                evidence.put("ordinaryProductRegressionPassed", ordinaryPassed);
                evidence.put("nativeLoanTransactions", queryLong("select count(*) from m_loan_transaction"));
                evidence.put("nativeGlEntries", queryLong("select count(*) from acc_gl_journal_entry"));
                evidence.put("pendingOutboxEvents", queryLong("select count(*) from m_mnzl_r_event where delivered_at is null"));
                evidence.set("assertions", json.value(List.of("historical-purchase-without-cash-or-risk",
                        "historical-partial-reconciliation", "historical-risk-and-funding-snapshots", "exact-face-and-small-cheque",
                        "actual-native-journal-readback", "idempotent-retry", "book-key-and-developer-scope", "native-scope-migration",
                        "changed-payload-conflict", "stale-version", "scope-conflict", "late-event-failure-rolls-back-native-and-subledger",
                        "retry-after-rollback", "ordinary-loan-disbursement-and-repayment", "hel-native-noncash-clearing",
                        "separate-tenant-database-isolation", "rate-reset", "impairment", "frozen-period-close", "closed-period-rejection",
                        "due-collection-reversal", "canonical-borrower-without-financial-effects", "partial-and-full-settlement",
                        "developer-cash-settlement", "cashless-substitution-carries-basis", "substitution-transfers-lot-controls",
                        "forecast-stage-transitions", "impaired-reversal-restores-allowance",
                        "independent-controls-detect-mirrored-corruption", "future-close-rejected",
                        "catch-up-close-skips-accounts-already-ahead", "preparing-close-blocks-historical-posting",
                        "developer-payment-crosses-receivable-due-date", "developer-buyback-no-share", "workout-release",
                        "workout-exchange", "workout-modification-and-writeoff", "immutable-event-correction",
                        "funding-actual360-no-capitalization", "hel-native-financed-fees", "persisted-native-configuration-readback",
                        "native-hel-historical-repayment-snapshot", "configuration-legacy-migration-preserves-payloads",
                        "configuration-activation-cas-and-exact-replay", "configuration-freezes-used-routing",
                        "configuration-historical-proof", "stage-three-writeoff-later-recovery",
                        "recovery-payer-and-exact-transaction-readback", "developer-lot-impairment-after-due",
                        "missing-and-expired-lot-forecasts-block-close", "offsetting-missing-native-journals-rejected",
                        "unregistered-native-transaction-rejected", "bound-historical-grant-substitution-rejected",
                        "bound-historical-grant-atomic-retry", "legacy-grant-new-effects-rejected",
                        "historical-grant-issuer-policy-preserved", "office-closure-inclusive-posting-boundary",
                        "office-closure-native-first-serialization", "office-closure-snapshot-before-close",
                        "office-closure-durable-replay", "period-proof-population-and-gross-controls",
                        "period-proof-zero-and-hel-exclusion", "period-proof-missing-extra-and-cross-date", "period-proof-event-integrity",
                        "simple-accretion-pinned-on-booking", "simple-accretion-impairment-and-reset-from-reloaded-segment",
                        "simple-accretion-lot-and-event-version", "mixed-version-developer-settlement-per-position-versions",
                        "project-rate-booking-pins-basis-and-accretion", "project-rate-reset-refused-without-effects",
                        "admin-fee-legacy-history-read-under-current-names", "admin-fee-legacy-command-replay",
                        "admin-fee-segment-snapshot-migration", "admin-fee-upfront-refused-on-legacy-account-set",
                        "admin-fee-account-set-migration", "admin-fee-upfront-purchase-journal", "admin-fee-deferred-fee-route-preserved",
                        "admin-fee-legacy-revision-period-proof", "cash-receipt-reversal")));
                Files.writeString(Path.of("build/receivables-database-evidence.json"), json.write(evidence));

            }
        }
    }

    private JdbcDatabaseContainer<?> container(String database) {
        return switch (database) {
            case "mariadb" -> new MariaDBContainer<>("mariadb:11.5.2").withDatabaseName("fineract_tenants").withUsername("root")
                    .withPassword("receivables-test");
            case "mysql" -> new MySQLContainer<>("mysql:9.1").withDatabaseName("fineract_tenants").withUsername("root")
                    .withPassword("receivables-test");
            case "postgresql" -> new PostgreSQLContainer<>("postgres:17.4").withDatabaseName("fineract_tenants").withUsername("root")
                    .withPassword("receivables-test");
            default -> throw new IllegalArgumentException(database);
        };
    }

    JsonNode request(String method, String path, JsonNode payload, int... statuses) throws Exception {
        return requestMapping(method, path, payload,
                payload != null && payload.has("accountMappingRevisionId") ? payload.path("accountMappingRevisionId").asText()
                        : "mapping-1",
                statuses);
    }

    JsonNode requestMapping(String method, String path, JsonNode payload, String mapping, int... statuses) throws Exception {
        var builder = HttpRequest.newBuilder(URI.create(base + path)).timeout(Duration.ofSeconds(90))
                .header("Authorization",
                        "Basic " + Base64.getEncoder().encodeToString(authentication.getBytes(java.nio.charset.StandardCharsets.UTF_8)))
                .header("Fineract-Platform-TenantId", activeTenant).header("Content-Type", "application/json")
                .header("X-MNZL-Account-Mapping", mapping);
        var response = http.send(builder
                .method(method,
                        payload == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(json.write(payload)))
                .build(), HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).withFailMessage("%s %s: %s", method, path, response.body())
                .isIn(java.util.Arrays.stream(statuses).boxed().toList());
        return json.read(response.body());
    }

    ObjectNode issueHistory(ObjectNode command) throws Exception {
        ObjectNode grant = ((ObjectNode) command.get("executionAuthorization")).deepCopy();
        grant.set("mode", command.get("executionMode"));
        grant.put("commandPayloadHash", json.hash(command));
        assertThat(request("POST", PREFIX + "/authorizations/v2", grant, 200)).isEqualTo(grant);
        return grant;
    }

    ObjectNode scope() {
        return json.object().put("developerOrganizationId", "developer");
    }

    private ObjectNode versions() {
        ObjectNode value = json.object();
        value.put("calculationVersion", "EG_RECEIVABLES_ACT360_DAILY_V1");
        value.put("productPolicyCode", "EG_RECEIVABLES_V1");
        value.put("schemaVersion", "1");
        value.put("policyRevisionId", "policy-1");
        value.put("calculatorBuild", "build-1");
        return value;
    }

    ObjectNode command(String type, String operation, String subject, String kind) {
        ObjectNode command = json.object();
        command.put("commandType", type);
        command.put("executionMode", "CURRENT");
        command.putNull("executionAuthorization");
        command.put("accountMappingRevisionId", "mapping-1");
        command.put("operationId", operation);
        command.put("idempotencyKey", operation);
        command.put("expectedVersion", "0");
        command.put("businessDate", today.toString());
        command.put("basisHash", "0".repeat(64));
        command.set("scope", scope());
        command.put("subjectId", subject);
        command.put("subjectKind", kind);
        command.set("affectedAccountVersions", json.value(List.of()));
        command.put("executionScopeHash", "0".repeat(64));
        command.put("actorId", "operator");
        command.set("approverIds", json.value(List.of("approver")));
        command.set("approvalEvidenceIds", json.value(List.of("approved")));
        return command;
    }

    private void setupProductAndControls() throws Exception {
        request("PUT", "/currencies", json.read("{\"currencies\":[\"EGP\"]}"), 200);
        int code = 100;
        for (String semantic : ReceivablesConfiguration.ACCOUNTS.stream().sorted().toList()) {
            ObjectNode account = json.object();
            account.put("name", semantic);
            account.put("glCode", Integer.toString(code++));
            account.put("type",
                    semantic.endsWith("Income") ? 4
                            : semantic.endsWith("Expense") || semantic.equals("modificationGainLoss") ? 5
                                    : java.util.Set.of("developerPayable", "fundingPrincipal", "fundingInterestPayable", "cashUnapplied")
                                            .contains(semantic) ? 2 : 1);
            account.put("usage", 1);
            account.put("manualEntriesAllowed", true);
            account.put("description", "Isolated Flex integration");
            accounts.put(semantic, request("POST", "/glaccounts", account, 200).path("resourceId").asLong());
        }
        ObjectNode product = (ObjectNode) json.read(
                "{\"name\":\"Purchased receivable\",\"shortName\":\"FLEX\",\"currencyCode\":\"EGP\",\"locale\":\"en\",\"digitsAfterDecimal\":2,\"inMultiplesOf\":0,\"principal\":1000,\"numberOfRepayments\":3,\"repaymentEvery\":1,\"repaymentFrequencyType\":2,\"interestRatePerPeriod\":0,\"interestRateFrequencyType\":2,\"amortizationType\":1,\"interestType\":0,\"interestCalculationPeriodType\":1,\"inArrearsTolerance\":0,\"transactionProcessingStrategyCode\":\"mifos-standard-strategy\",\"accountingRule\":1,\"isInterestRecalculationEnabled\":false,\"daysInMonthType\":1,\"daysInYearType\":1}");
        long productId = request("POST", "/loanproducts", product, 200).path("resourceId").asLong();
        request("PUT", "/mnzl/loan-products/" + productId + "/strategies", json.read(
                "{\"instrumentCode\":\"MNZL_PURCHASED_RECEIVABLE\",\"scheduleStrategyCode\":\"MNZL_FIXED_RECEIVABLE\",\"chargeStrategyCode\":\"MNZL_NO_BORROWER_CHARGES\",\"cobStrategyCode\":\"MNZL_DUE_INSTALLMENTS\"}"),
                200);
        ObjectNode configuration = versions();
        configuration.put("accountMappingRevisionId", "mapping-1");
        configuration.put("productId", Long.toString(productId));
        configuration.put("officeId", "1");
        configuration.put("integrationUserId", "1");
        setupOrdinaryProduct();
        for (JsonNode setting : request("GET", "/configurations", null, 200).path("globalConfiguration")) {
            if (setting.path("name").asText().equals("paymenttype-applicable-for-disbursement-charges")) {
                request("PUT", "/configurations/" + setting.path("id").asLong(), json.read("{\"enabled\":true}"), 200);
            }
        }

        configuration.put("helPaymentTypeId", Long.toString(helPaymentTypeId));
        configuration.put("helProductId", Long.toString(ordinaryProductId));
        configuration.put("bankAccountReference", "test-bank");
        configuration.set("accountMap", accountMap(false));
        assertThat(request("POST", PREFIX + "/configuration", configuration, 200).path("productConfigurationReady").asBoolean()).isTrue();
        ObjectNode readback = (ObjectNode) request("GET", PREFIX + "/configuration", null, 200);
        assertThat(readback.path("accountMap")).containsExactlyInAnyOrderElementsOf(configuration.path("accountMap"));
        readback.remove("accountMap");
        ObjectNode expected = configuration.deepCopy();
        expected.remove("accountMap");
        assertThat(readback).isEqualTo(expected);
    }

    /**
     * Production history starts on the legacy account set, so mapping-1 routes the deferred fee under its legacy key
     * and has no admin fee income; the admin fee set routes the same deferred fee account under its current key.
     */
    JsonNode accountMap(boolean adminFee) {
        List<JsonNode> mapping = new ArrayList<>();
        accounts.forEach((key, id) -> {
            if (!adminFee && key.equals(ReceivablesConfiguration.ADMIN_FEE_INCOME)) {
                return;
            }
            ObjectNode row = json.object();
            row.put("accountKey", !adminFee && key.equals("deferredAdminFee") ? ReceivablesLegacy.DEFERRED_FEE_ACCOUNT : key);
            row.put("nativeGlAccountId", id.toString());
            mapping.add(row);
        });
        return json.value(mapping);
    }

    JsonNode purchase(String id) throws Exception {
        return purchase(id, "1", "99999");
    }

    JsonNode purchase(String id, String first, String second) throws Exception {
        return purchase(id, first, second, "acquisition-" + today);
    }

    JsonNode purchase(String id, String first, String second, String acquisitionId) throws Exception {
        return request("POST", PREFIX + "/commands", preparePurchase(id, first, second, acquisitionId), 200);
    }

    JsonNode purchase(String id, String first, String second, String acquisitionId, String calculationVersion) throws Exception {
        return request("POST", PREFIX + "/commands", preparePurchase(id, first, second, acquisitionId, calculationVersion), 200);
    }

    ObjectNode preparePurchase(String id, String first, String second, String acquisitionId) throws Exception {
        return preparePurchase(id, first, second, acquisitionId, "EG_RECEIVABLES_ACT360_DAILY_V1");
    }

    ObjectNode preparePurchase(String id, String first, String second, String acquisitionId, String calculationVersion) throws Exception {
        ObjectNode basis = versions();
        basis.put("calculationVersion", calculationVersion);
        basis.put("settlementDate", today.toString());
        basis.put("corridorObservationId", "rate");
        basis.put("corridorRate", "0.24");
        basis.put("spread", "0");
        basis.put("feeRate", "0.01");
        basis.put("sourceVersion", "1");
        basis.put("sourceHash", "0".repeat(64));
        basis.set("acceptedAccountPrices", json.value(List.of()));
        List<JsonNode> flows = new ArrayList<>();
        for (int i = 0; i < 2; i++) {
            ObjectNode flow = json.object();
            flow.put("cashflowId", id + "-" + i);
            flow.put("receivableId", id);
            flow.put("installmentId", id + "-" + i);
            flow.put("dueDate", today.plusDays(i == 0 ? 45 : 90).toString());
            flow.put("amountMinor", i == 0 ? first : second);
            flow.put("currency", "EGP");
            flow.put("scheduleVersionId", "schedule-1");
            flows.add(flow);
        }
        basis.set("cashflows", json.value(flows));
        ObjectNode calculate = versions();
        calculate.put("calculationVersion", calculationVersion);
        calculate.put("calculationType", "PRICE");
        calculate.set("basis", basis);
        calculate.put("basisHash", json.hash(basis));
        JsonNode pricing = request("POST", PREFIX + "/calculate", calculate, 200).path("pricing").path("accounts").get(0);
        ObjectNode accepted = json.object();
        for (String field : List.of("accountId", "grossPurchasePriceMinor", "adminFeeMinor", "netPurchaseCashMinor")) {
            accepted.set(field, pricing.get(field));
        }
        basis.set("acceptedAccountPrices", json.value(List.of(accepted)));
        ObjectNode source = json.object();
        source.put("bankSourceId", id + "-bank");
        source.put("bankAccountReference", "test-bank");
        source.put("verificationEvidenceId", "verified");
        source.put("valueDate", today.toString());
        source.put("currency", "EGP");
        source.set("amountMinor", accepted.get("netPurchaseCashMinor"));
        source.put("direction", "OUTGOING");
        ObjectNode allocation = json.object();
        allocation.put("allocationId", id + "-advance");
        allocation.put("kind", "ACQUISITION_ADVANCE");
        allocation.put("dealId", "deal");
        allocation.put("accountId", id);
        allocation.put("beneficiaryReferenceId", "developer");
        allocation.set("amountMinor", accepted.get("netPurchaseCashMinor"));
        source.set("allocations", json.value(List.of(allocation)));
        ObjectNode cash = command("RECORD_CASH_MOVEMENT", id + "-cash", "deal", "DEAL");
        cash.set("source", source);
        request("POST", PREFIX + "/commands", cash, 200);
        ObjectNode book = command("BOOK_PURCHASE", id + "-book", id, "RECEIVABLE");
        book.put("accountId", id);
        book.put("dealId", "deal");
        book.set("acquisition", json.value(Map.of("id", acquisitionId, "developerReferenceId", "developer", "sourceReferenceId",
                "offer-" + today, "effectiveDate", today.toString())));
        book.put("customerReferenceId", id + "-customer");
        book.set("acquisitionClearingAllocationIds", json.value(List.of(id + "-advance")));
        book.set("basis", basis);
        book.put("basisHash", json.hash(basis));
        ObjectNode forecast = json.object();
        forecast.put("forecastId", id + "-forecast");
        forecast.put("forecastVersion", "1");
        forecast.put("asOfDate", today.toString());
        forecast.put("validThroughDate", today.plusDays(365).toString());
        forecast.put("stage", "STAGE_1");
        forecast.put("contentHash", "0".repeat(64));
        List<JsonNode> recoveries = new ArrayList<>();
        for (JsonNode flow : flows) {
            ObjectNode recovery = json.object();
            recovery.set("sourceCashflowId", flow.get("cashflowId"));
            LocalDate forecastDate = LocalDate.parse(flow.path("dueDate").asText());
            LocalDate firstClose = (id.equals("developer-impaired-account") ? today : startDate).plusDays(45).withDayOfMonth(1)
                    .plusMonths(1);
            recovery.put("date", forecastDate.isBefore(firstClose) ? firstClose.plusDays(1).toString() : forecastDate.toString());
            recovery.set("amountMinor", flow.get("amountMinor"));
            recovery.put("payer", "BORROWER");
            recoveries.add(recovery);
        }
        ObjectNode scenario = json.object();
        scenario.put("scenarioId", "contractual");
        scenario.put("probability", "1");
        if (today.equals(startDate) || id.equals("developer-impaired-account")) {
            scenario.put("defaultDate", today.plusDays(45).toString());
        } else {
            scenario.putNull("defaultDate");
        }
        scenario.set("recoveries", json.value(recoveries));
        forecast.set("scenarios", json.value(List.of(scenario)));
        book.set("riskForecast", forecast);
        bookingCommands.put(id, book);
        return book;
    }

    long queryLong(String sql) throws Exception {
        try (var connection = DriverManager.getConnection(tenantUrl, databaseUser, databasePassword);
                var statement = connection.createStatement();
                var rows = statement.executeQuery(sql)) {
            rows.next();
            return rows.getLong(1);
        }
    }

    String queryText(String sql) throws Exception {
        try (var connection = DriverManager.getConnection(tenantUrl, databaseUser, databasePassword);
                var statement = connection.createStatement();
                var rows = statement.executeQuery(sql)) {
            assertThat(rows.next()).isTrue();
            return rows.getString(1);
        }
    }

    String queryText(String sql, Object... parameters) throws Exception {
        try (var connection = DriverManager.getConnection(tenantUrl, databaseUser, databasePassword);
                var statement = connection.prepareStatement(sql)) {
            for (int index = 0; index < parameters.length; index++) {
                statement.setObject(index + 1, parameters[index]);
            }
            try (var rows = statement.executeQuery()) {
                assertThat(rows.next()).isTrue();
                return rows.getString(1);
            }
        }
    }

    List<List<String>> queryRows(String sql, Object... parameters) throws Exception {
        try (var connection = DriverManager.getConnection(tenantUrl, databaseUser, databasePassword);
                var statement = connection.prepareStatement(sql)) {
            for (int index = 0; index < parameters.length; index++) {
                statement.setObject(index + 1, parameters[index]);
            }
            try (var rows = statement.executeQuery()) {
                List<List<String>> result = new ArrayList<>();
                while (rows.next()) {
                    List<String> row = new ArrayList<>();
                    for (int column = 1; column <= rows.getMetaData().getColumnCount(); column++) {
                        row.add(rows.getString(column));
                    }
                    result.add(row);
                }
                return result;
            }
        }
    }

    void migrateLegacyHistoricalPurchases() throws Exception {
        for (String column : List.of("risk_assessment_status", "historical_purchase_minor", "unreconciled_purchase_minor")) {
            executeSql("alter table m_mnzl_r_account drop column " + column);
        }
        executeSql("delete from m_permission where code='RECORD_HISTORICAL_MNZL_RECEIVABLES'");
        executeSql("delete from DATABASECHANGELOG where id='mnzl-historical-purchases-5'");
        try (var connection = DriverManager.getConnection(tenantUrl, databaseUser, databasePassword)) {
            var database = liquibase.database.DatabaseFactory.getInstance()
                    .findCorrectDatabaseImplementation(new liquibase.database.jvm.JdbcConnection(connection));
            try (var migration = new liquibase.Liquibase("db/custom-changelog/0005_mnzl_historical_purchases.xml",
                    new liquibase.resource.ClassLoaderResourceAccessor(), database)) {
                migration.update(new liquibase.Contexts());
            }
        }
        // This test mutates a live schema; recycle pooled sessions whose prepared SELECT * metadata predates the DDL.
        java.lang.management.ManagementFactory.getPlatformMBeanServer().invoke(
                new javax.management.ObjectName("com.zaxxer.hikari:type=Pool (fineract_default_pool)"), "softEvictConnections",
                new Object[0], new String[0]);
    }

    void migrateLegacyConfiguration() throws Exception {
        executeSql("drop table m_mnzl_r_configuration_activation");
        executeSql("drop table m_mnzl_r_configuration_revision");
        executeSql("delete from DATABASECHANGELOG where id='mnzl-receivables-configuration-revisions-3'");
        try (var connection = DriverManager.getConnection(tenantUrl, databaseUser, databasePassword)) {
            var database = liquibase.database.DatabaseFactory.getInstance()
                    .findCorrectDatabaseImplementation(new liquibase.database.jvm.JdbcConnection(connection));
            try (var migration = new liquibase.Liquibase("db/custom-changelog/0003_mnzl_receivables_configuration_revisions.xml",
                    new liquibase.resource.ClassLoaderResourceAccessor(), database)) {
                migration.update(new liquibase.Contexts());
            }
        }
    }

    /** Re-runs the admin fee changeset over whatever segment snapshots the database now holds. */
    void migrateAdminFee() throws Exception {
        executeSql("delete from DATABASECHANGELOG where id='mnzl-receivables-admin-fee-8'");
        try (var connection = DriverManager.getConnection(tenantUrl, databaseUser, databasePassword)) {
            var database = liquibase.database.DatabaseFactory.getInstance()
                    .findCorrectDatabaseImplementation(new liquibase.database.jvm.JdbcConnection(connection));
            try (var migration = new liquibase.Liquibase("db/custom-changelog/0008_mnzl_receivables_admin_fee.xml",
                    new liquibase.resource.ClassLoaderResourceAccessor(), database)) {
                migration.update(new liquibase.Contexts());
            }
        }
    }

    /** Re-runs the native scope changeset over whatever stored copies the database now holds. */
    void migrateNativeScope() throws Exception {
        executeSql("delete from DATABASECHANGELOG where id='mnzl-receivables-book-key-9'");
        try (var connection = DriverManager.getConnection(tenantUrl, databaseUser, databasePassword)) {
            var database = liquibase.database.DatabaseFactory.getInstance()
                    .findCorrectDatabaseImplementation(new liquibase.database.jvm.JdbcConnection(connection));
            try (var migration = new liquibase.Liquibase("db/custom-changelog/0009_mnzl_receivables_book_key.xml",
                    new liquibase.resource.ClassLoaderResourceAccessor(), database)) {
                migration.update(new liquibase.Contexts());
            }
        }
    }

    void executeSql(String sql) throws Exception {
        try (var connection = DriverManager.getConnection(tenantUrl, databaseUser, databasePassword);
                var statement = connection.createStatement()) {
            statement.execute(sql);
        }
    }

    void executeSql(String sql, Object... parameters) throws Exception {
        try (var connection = DriverManager.getConnection(tenantUrl, databaseUser, databasePassword);
                var statement = connection.prepareStatement(sql)) {
            for (int index = 0; index < parameters.length; index++) {
                statement.setObject(index + 1, parameters[index]);
            }
            statement.execute();
        }
    }

    Map<String, Long> counts() throws Exception {
        Map<String, Long> counts = new LinkedHashMap<>();
        for (String table : List.of("m_client", "m_loan", "m_loan_transaction", "acc_gl_journal_entry", "m_mnzl_r_account",
                "m_mnzl_r_command", "m_mnzl_r_event", "m_mnzl_r_segment", "m_mnzl_r_journal_line", "m_mnzl_r_cash_source",
                "m_mnzl_r_cash_allocation", "m_mnzl_r_acquisition")) {
            counts.put(table, queryLong("select count(*) from " + table));
        }
        return counts;
    }

    private void verifyPurchaseAndIdempotency(JsonNode booked) throws Exception {
        JsonNode account = request("GET", PREFIX + "/accounts/account-1", null, 200);
        long loan = Long.parseLong(account.path("nativeLoanId").asText());
        // Without a display name the client is labelled by its reference, under the hashed external ID.
        JsonNode client = request("GET", "/clients/" + account.path("nativeClientId").asText(), null, 200);
        assertThat(client.path("displayName").asText()).isEqualTo("account-1-customer");
        assertThat(client.path("externalId").asText()).startsWith("R").hasSize(65).doesNotContain("customer");
        JsonNode ordinaryLoan = request("GET", "/loans/" + loan + "?associations=repaymentSchedule", null, 200);
        assertThat(ordinaryLoan.path("chargeOffBehaviour").path("id").asText()).isEqualTo("REGULAR");
        assertThat(ordinaryLoan.path("summary").path("principalOutstanding").decimalValue()).isEqualByComparingTo("1000.00");
        assertThat(account.path("position").path("contractualOutstandingMinor").asText()).isEqualTo("100000");
        assertThat(queryLong("select count(*) from m_loan_repayment_schedule where loan_id=" + loan + " and principal_amount=0.01"))
                .isEqualTo(1);
        assertThat(queryLong("select sum(principal_amount*100) from m_loan_repayment_schedule where loan_id=" + loan)).isEqualTo(100000);
        assertThat(queryLong("select count(*) from m_loan_transaction where loan_id=" + loan + " and transaction_type_enum=1")).isZero();
        Map<String, Long> before = counts();
        ObjectNode command = bookingCommands.get("account-1");
        assertThat(request("POST", PREFIX + "/commands", command, 200)).isEqualTo(booked);
        assertThat(counts()).isEqualTo(before);
        ObjectNode conflict = command.deepCopy();
        conflict.put("customerReferenceId", "different-customer");
        assertThat(request("POST", PREFIX + "/commands", conflict, 409).path("code").asText()).isEqualTo("IDEMPOTENCY_CONFLICT");
        ObjectNode reset = command("RESET_RATE", "stale-reset", "account-1", "RECEIVABLE");
        reset.put("corridorObservationId", "new-rate");
        reset.put("corridorRate", "0.30");
        reset.put("spread", "0");
        reset.put("developerAdjustmentDueDate", today.plusDays(45).toString());
        assertThat(request("POST", PREFIX + "/commands", reset, 409).path("code").asText()).isEqualTo("ACCOUNT_VERSION_CHANGED");
        reset.put("expectedVersion", "1");
        ((ObjectNode) reset.get("scope")).put("developerOrganizationId", "other-developer");
        assertThat(request("POST", PREFIX + "/commands", reset, 403).path("code").asText()).isEqualTo("OWNERSHIP_CONFLICT");
        assertThat(counts()).isEqualTo(before);
        JsonNode controls = request("GET", PREFIX + "/controls?businessDate=" + today + "&boundarySide=AFTER_EVENTS", null, 200);
        for (JsonNode balance : controls.path("balances")) {
            assertThat(balance.path("differenceMinor").asText()).isEqualTo("0");
        }
        assertThat(controls.path("nativeContractualOutstandingMinor").asText()).isEqualTo("100000");
    }

    private void verifyRollback(String database) throws Exception {
        // Reuse committed acquisition cash through a second allocation; failure is injected only at final outbox
        // insertion.
        ObjectNode original = bookingCommands.get("account-1");
        ObjectNode failed = original.deepCopy();
        failed.put("operationId", "failed-book");
        failed.put("idempotencyKey", "failed-book");
        failed.put("accountId", "account-rollback");
        failed.put("subjectId", "account-rollback");
        failed.put("customerReferenceId", "rollback-customer");
        ObjectNode basis = (ObjectNode) failed.get("basis");
        for (JsonNode flow : basis.get("cashflows")) {
            ObjectNode changed = (ObjectNode) flow;
            changed.put("receivableId", "account-rollback");
            changed.put("cashflowId", changed.path("cashflowId").asText().replace("account-1", "account-rollback"));
            changed.put("installmentId", changed.path("installmentId").asText().replace("account-1", "account-rollback"));
        }
        ObjectNode risk = (ObjectNode) failed.get("riskForecast");
        risk.put("forecastId", "rollback-forecast");
        for (JsonNode scenario : risk.get("scenarios")) {
            for (JsonNode recovery : scenario.get("recoveries")) {
                ((ObjectNode) recovery).put("sourceCashflowId",
                        recovery.path("sourceCashflowId").asText().replace("account-1", "account-rollback"));
            }
        }
        ((ObjectNode) basis.get("acceptedAccountPrices").get(0)).put("accountId", "account-rollback");
        failed.put("basisHash", json.hash(basis));
        // A new bank movement gives this command independent, unconsumed acquisition funding.
        JsonNode accepted = basis.get("acceptedAccountPrices").get(0);
        ObjectNode cash = command("RECORD_CASH_MOVEMENT", "rollback-cash", "deal", "DEAL");
        ObjectNode source = json.object();
        source.put("bankSourceId", "rollback-bank");
        source.put("bankAccountReference", "test-bank");
        source.put("verificationEvidenceId", "verified");
        source.put("valueDate", today.toString());
        source.put("currency", "EGP");
        source.set("amountMinor", accepted.get("netPurchaseCashMinor"));
        source.put("direction", "OUTGOING");
        ObjectNode allocation = json.object();
        allocation.put("allocationId", "rollback-advance");
        allocation.put("kind", "ACQUISITION_ADVANCE");
        allocation.put("dealId", "deal");
        allocation.put("accountId", "account-rollback");
        allocation.put("beneficiaryReferenceId", "developer");
        allocation.set("amountMinor", accepted.get("netPurchaseCashMinor"));
        source.set("allocations", json.value(List.of(allocation)));
        cash.set("source", source);
        request("POST", PREFIX + "/commands", cash, 200);
        failed.set("acquisitionClearingAllocationIds", json.value(List.of("rollback-advance")));
        ((ObjectNode) failed.get("acquisition")).put("id", "rollback-acquisition");
        Map<String, Long> before = counts();
        if (database.equals("postgresql")) {
            executeSql(
                    "CREATE FUNCTION flex_fail_event() RETURNS trigger LANGUAGE plpgsql AS $$ BEGIN RAISE EXCEPTION 'flex-injected-event-failure'; END $$");
            executeSql("CREATE TRIGGER flex_fail_event BEFORE INSERT ON m_mnzl_r_event FOR EACH ROW EXECUTE FUNCTION flex_fail_event()");
        } else {
            executeSql(
                    "CREATE TRIGGER flex_fail_event BEFORE INSERT ON m_mnzl_r_event FOR EACH ROW SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='flex-injected-event-failure'");
        }
        try {
            request("POST", PREFIX + "/commands", failed, 500);
            assertThat(counts()).isEqualTo(before);
            assertThat(queryLong("select count(*) from m_mnzl_r_cash_allocation where allocation_id='rollback-advance' and used_minor='0'"))
                    .isEqualTo(1);
        } finally {
            executeSql(database.equals("postgresql") ? "DROP TRIGGER flex_fail_event ON m_mnzl_r_event" : "DROP TRIGGER flex_fail_event");
            if (database.equals("postgresql")) {
                executeSql("DROP FUNCTION flex_fail_event()");
            }
        }
        JsonNode retried = request("POST", PREFIX + "/commands", failed, 200);
        assertThat(retried.path("nativeTransactionIds").size()).isEqualTo(1);
        assertThat(queryLong("select count(*) from m_mnzl_r_command where operation_id='failed-book'")).isEqualTo(1);
    }

    private void setupOrdinaryProduct() throws Exception {
        ObjectNode product = (ObjectNode) json.read(
                "{\"name\":\"Ordinary loan regression\",\"shortName\":\"ORD\",\"currencyCode\":\"EGP\",\"locale\":\"en\",\"digitsAfterDecimal\":2,\"inMultiplesOf\":0,\"principal\":1000,\"numberOfRepayments\":3,\"repaymentEvery\":1,\"repaymentFrequencyType\":2,\"interestRatePerPeriod\":2,\"interestRateFrequencyType\":2,\"amortizationType\":1,\"interestType\":0,\"interestCalculationPeriodType\":1,\"inArrearsTolerance\":0,\"transactionProcessingStrategyCode\":\"mifos-standard-strategy\",\"accountingRule\":2,\"isInterestRecalculationEnabled\":false,\"daysInMonthType\":1,\"daysInYearType\":1}");
        for (String field : List.of("fundSourceAccountId", "loanPortfolioAccountId", "transfersInSuspenseAccountId")) {
            product.put(field, accounts.get("bank"));
        }
        product.put("loanPortfolioAccountId", accounts.get("contractualReceivable"));
        for (String field : List.of("interestOnLoanAccountId", "incomeFromFeeAccountId", "incomeFromPenaltyAccountId",
                "incomeFromRecoveryAccountId")) {
            product.put(field, accounts.get("portfolioInterestIncome"));
        }
        product.put("writeOffAccountId", accounts.get("impairmentExpense"));
        product.put("overpaymentLiabilityAccountId", accounts.get("developerPayable"));
        ObjectNode payment = json.object();
        payment.put("name", "HEL clearing");
        payment.put("description", "Noncash settlement clearing");
        payment.put("isCashPayment", false);
        payment.put("position", 0);
        helPaymentTypeId = request("POST", "/paymenttypes", payment, 200).path("resourceId").asLong();
        product.set("paymentChannelToFundSourceMappings", json
                .value(List.of(Map.of("paymentTypeId", helPaymentTypeId, "fundSourceAccountId", accounts.get("helSettlementClearing")))));
        ordinaryProductId = request("POST", "/loanproducts", product, 200).path("resourceId").asLong();
    }

    private boolean ordinaryRegression() throws Exception {
        ObjectNode client = json.object();
        client.put("officeId", 1);
        client.put("legalFormId", 1);
        client.put("firstname", "Ordinary");
        client.put("lastname", "Borrower");
        client.put("active", true);
        client.put("activationDate", today.toString());
        client.put("dateFormat", "yyyy-MM-dd");
        client.put("locale", "en");
        long clientId = request("POST", "/clients", client, 200).path("resourceId").asLong();
        ObjectNode loan = json.object();
        loan.put("clientId", clientId);
        loan.put("productId", ordinaryProductId);
        loan.put("principal", 1000);
        loan.put("numberOfRepayments", 3);
        loan.put("repaymentEvery", 1);
        loan.put("repaymentFrequencyType", 2);
        loan.put("interestRatePerPeriod", 2);
        loan.put("interestRateFrequencyType", 2);
        loan.put("amortizationType", 1);
        loan.put("interestType", 0);
        loan.put("interestCalculationPeriodType", 1);
        loan.put("transactionProcessingStrategyCode", "mifos-standard-strategy");
        loan.put("expectedDisbursementDate", today.toString());
        loan.put("submittedOnDate", today.toString());
        loan.put("loanTermFrequency", 3);
        loan.put("loanTermFrequencyType", 2);
        loan.put("loanType", "individual");
        loan.put("dateFormat", "yyyy-MM-dd");
        loan.put("locale", "en");
        long id = request("POST", "/loans", loan, 200).path("loanId").asLong();
        ObjectNode approve = json.object();
        approve.put("approvedOnDate", today.toString());
        approve.put("dateFormat", "yyyy-MM-dd");
        approve.put("locale", "en");
        request("POST", "/loans/" + id + "?command=approve", approve, 200);
        ObjectNode disburse = json.object();
        disburse.put("actualDisbursementDate", today.toString());
        disburse.put("dateFormat", "yyyy-MM-dd");
        disburse.put("locale", "en");
        request("POST", "/loans/" + id + "?command=disburse", disburse, 200);
        ObjectNode repay = json.object();
        repay.put("transactionDate", today.toString());
        repay.put("transactionAmount", 100);
        repay.put("dateFormat", "yyyy-MM-dd");
        repay.put("locale", "en");
        request("POST", "/loans/" + id + "/transactions?command=repayment", repay, 200);
        boolean valid = queryLong(
                "select count(*) from m_loan_transaction where loan_id=" + id + " and transaction_type_enum in (1,2)") == 2
                && queryLong("select sum(interest_amount*100) from m_loan_repayment_schedule where loan_id=" + id) > 0;
        assertThat(valid).isTrue();
        assertThat(queryLong(
                "select count(*) from acc_gl_journal_entry j join m_loan_transaction t on t.id=j.loan_transaction_id where t.loan_id="
                        + id))
                .isGreaterThanOrEqualTo(4);
        assertThat(queryLong("select count(*) from m_loan_repayment_schedule where loan_id=" + id)).isEqualTo(3);
        assertThat(queryLong("select sum(principal_amount*100) from m_loan_repayment_schedule where loan_id=" + id)).isEqualTo(100000);
        assertThat(queryLong("select sum(case when j.type_enum=2 then j.amount*100 else -j.amount*100 end) "
                + "from acc_gl_journal_entry j join m_loan_transaction t on t.id=j.loan_transaction_id where t.loan_id=" + id)).isZero();
        assertThat(queryLong("select sum(case when j.type_enum=2 then j.amount*100 else -j.amount*100 end) "
                + "from acc_gl_journal_entry j join m_loan_transaction t on t.id=j.loan_transaction_id where t.loan_id=" + id
                + " and j.account_id=" + accounts.get("bank"))).isEqualTo(-90000);
        loan.put("externalId", "hel-test-loan");
        long helLoan = request("POST", "/loans", loan, 200).path("loanId").asLong();
        request("POST", "/loans/" + helLoan + "?command=approve", approve, 200);
        ObjectNode fund = command("FUND_HEL_TO_SETTLEMENT_CLEARING", "hel-fund", "hel-test-loan", "HEL_LOAN");
        fund.put("applicationId", "hel-application");
        fund.put("dealId", "deal");
        fund.put("expectedNativeClientId", Long.toString(clientId));
        fund.put("loanExternalId", "hel-test-loan");
        fund.put("expectedPrincipalMinor", "100000");
        fund.put("expectedFinancedFeesMinor", "0");
        fund.set("financedFeeIds", json.value(List.of()));
        JsonNode funded = request("POST", PREFIX + "/hel-funding/commands", fund, 200);
        assertThat(funded.path("clearingAmountMinor").asText()).isEqualTo("100000");
        assertThat(funded.path("nativeLoanStatus").asText()).isEqualTo("ACTIVE");
        assertThat(funded.path("nativeTransactionIds").size()).isEqualTo(1);
        assertThat(funded.path("journalIds").size()).isGreaterThanOrEqualTo(2);
        assertThat(request("POST", PREFIX + "/hel-funding/commands", fund, 200)).isEqualTo(funded);
        assertThat(queryLong("select sum(case when j.type_enum=2 then j.amount*100 else -j.amount*100 end) "
                + "from acc_gl_journal_entry j join m_loan_transaction t on t.id=j.loan_transaction_id where t.loan_id=" + helLoan
                + " and j.account_id=" + accounts.get("helSettlementClearing"))).isEqualTo(-100000);
        ObjectNode charge = (ObjectNode) json.read(
                "{\"name\":\"Financed origination\",\"currencyCode\":\"EGP\",\"amount\":10,\"chargeAppliesTo\":1,\"chargeTimeType\":1,\"chargeCalculationType\":1,\"chargePaymentMode\":0,\"active\":true,\"penalty\":false,\"locale\":\"en\"}");
        long chargeId = request("POST", "/charges", charge, 200).path("resourceId").asLong();
        loan.put("externalId", "hel-fee-loan");
        loan.set("charges", json.value(List.of(Map.of("chargeId", chargeId, "amount", 10))));
        long feeLoan = request("POST", "/loans", loan, 200).path("loanId").asLong();
        request("POST", "/loans/" + feeLoan + "?command=approve", approve, 200);
        long feeId = queryLong("select id from m_loan_charge where loan_id=" + feeLoan);
        fund.put("operationId", "hel-fee-fund");
        fund.put("idempotencyKey", "hel-fee-fund");
        fund.put("subjectId", "hel-fee-loan");
        fund.put("loanExternalId", "hel-fee-loan");
        fund.put("expectedFinancedFeesMinor", "1000");
        fund.set("financedFeeIds", json.value(List.of(Long.toString(feeId))));
        JsonNode feeFunding = request("POST", PREFIX + "/hel-funding/commands", fund, 200);
        assertThat(feeFunding.path("clearingAmountMinor").asText()).isEqualTo("99000");
        assertThat(feeFunding.path("nativeTransactionIds").size()).isEqualTo(2);
        assertThat(request("POST", PREFIX + "/hel-funding/commands", fund, 200)).isEqualTo(feeFunding);
        assertThat(queryLong("select sum(case when j.type_enum=2 then j.amount*100 else -j.amount*100 end) "
                + "from acc_gl_journal_entry j join m_loan_transaction t on t.id=j.loan_transaction_id where t.loan_id=" + feeLoan
                + " and j.account_id=" + accounts.get("helSettlementClearing"))).isEqualTo(-99000);
        verifyHistoricalHel(helLoan);
        return valid;
    }

    private void verifyHistoricalHel(long loanId) throws Exception {
        LocalDate fundedDate = today;
        String path = PREFIX + "/hel-loans/hel-test-loan?businessDate=";
        JsonNode frozen = request("GET", path + fundedDate, null, 200);
        assertThat(frozen.path("snapshotId").asText()).isNotBlank();
        assertThat(frozen.path("snapshotBusinessDate").asText()).isEqualTo(fundedDate.toString());
        assertThat(request("GET", path + fundedDate.minusDays(1), null, 409).path("code").asText()).isEqualTo("RECOVERY_REQUIRED");
        moveDate(today.plusDays(1));
        ObjectNode repayment = json.object();
        repayment.put("transactionDate", today.toString());
        repayment.put("transactionAmount", 100);
        repayment.put("dateFormat", "yyyy-MM-dd");
        repayment.put("locale", "en");
        request("POST", "/loans/" + loanId + "/transactions?command=repayment", repayment, 200);
        assertThat(request("GET", path + fundedDate, null, 200)).isEqualTo(frozen);
        JsonNode current = request("GET", path + today, null, 200);
        assertThat(current.path("snapshotId").asText()).isNotEqualTo(frozen.path("snapshotId").asText());
        assertThat(new java.math.BigDecimal(frozen.path("summary").path("totalOutstanding").asText())
                .subtract(new java.math.BigDecimal(current.path("summary").path("totalOutstanding").asText()))).isEqualByComparingTo("100");
        assertThat(current.path("transactions").size()).isGreaterThan(frozen.path("transactions").size());
        assertThat(current.path("transactions")).anySatisfy(tx -> {
            assertThat(tx.path("type").path("repayment").asBoolean()).isTrue();
            assertThat(new java.math.BigDecimal(tx.path("amount").asText())).isEqualByComparingTo("100");
        });
    }

    private void verifyTenantIsolation(org.springframework.context.ConfigurableApplicationContext application) throws Exception {
        executeSql("CREATE DATABASE fineract_other");
        try (var connection = DriverManager.getConnection(storeUrl, databaseUser, databasePassword)) {
            cloneTenantRow(connection, "tenant_server_connections", Map.of("id", 2L, "schema_name", "fineract_other"));
            cloneTenantRow(connection, "tenants",
                    Map.of("id", 2L, "identifier", "other", "name", "Other isolated tenant", "oltp_id", 2L, "report_id", 2L));
        }
        application.getBean(org.apache.fineract.infrastructure.core.service.migration.TenantDatabaseUpgradeService.class)
                .afterPropertiesSet();
        long firstLoan = Long.parseLong(request("GET", PREFIX + "/accounts/account-1", null, 200).path("nativeLoanId").asText());
        activeTenant = "other";
        try {
            assertThat(request("GET", "/currencies", null, 200).path("selectedCurrencyOptions").isArray()).isTrue();
            request("GET", "/loans/" + firstLoan, null, 404);
            request("GET", PREFIX + "/acquisitions/closing-one/accounts", null, 409);
            assertThat(request("GET", PREFIX + "/accounts/account-1", null, 409).path("code").asText()).isEqualTo("RECOVERY_REQUIRED");
        } finally {
            activeTenant = "default";
        }
    }

    @edu.umd.cs.findbugs.annotations.SuppressFBWarnings(value = "SQL_PREPARED_STATEMENT_GENERATED_FROM_NONCONSTANT_STRING", justification = "Only fixed test tenant tables and JDBC metadata supply identifiers; all copied values are bound parameters")
    private void cloneTenantRow(java.sql.Connection connection, String table, Map<String, Object> overrides) throws Exception {
        assertThat(table).isIn("tenant_server_connections", "tenants");
        try (var select = connection.createStatement(); var row = select.executeQuery("select * from " + table + " where id=1")) {
            assertThat(row.next()).isTrue();
            var metadata = row.getMetaData();
            List<String> columns = new ArrayList<>();
            List<Object> values = new ArrayList<>();
            for (int column = 1; column <= metadata.getColumnCount(); column++) {
                String name = metadata.getColumnName(column);
                columns.add(name);
                values.add(overrides.getOrDefault(name, row.getObject(column)));
            }
            try (var insert = connection.prepareStatement("insert into " + table + " (" + String.join(",", columns) + ") values ("
                    + String.join(",", java.util.Collections.nCopies(columns.size(), "?")) + ")")) {
                for (int index = 0; index < values.size(); index++) {
                    insert.setObject(index + 1, values.get(index));
                }
                assertThat(insert.executeUpdate()).isEqualTo(1);
            }
        }
    }

    String version(String id) throws Exception {
        return request("GET", PREFIX + "/accounts/" + id, null, 200).path("position").path("accountVersion").asText();
    }

    void moveDate(LocalDate date) throws Exception {
        JsonNode configurations = request("GET", "/configurations", null, 200);
        for (JsonNode configuration : configurations.path("globalConfiguration")) {
            if (configuration.path("name").asText().equals("enable-business-date")) {
                request("PUT", "/configurations/" + configuration.path("id").asLong(), json.read("{\"enabled\":true}"), 200);
            }
        }
        ObjectNode input = json.object();
        input.put("type", "BUSINESS_DATE");
        input.put("date", date.toString());
        input.put("dateFormat", "yyyy-MM-dd");
        input.put("locale", "en");
        request("POST", "/businessdate", input, 200);
        today = date;
    }

    private void verifyServicingAndClose() throws Exception {
        LocalDate boundary = startDate.plusDays(45).withDayOfMonth(1).plusMonths(1);
        purchase(PAYOFF_ACCOUNT, "50000", "50000", "acquisition-payoff");
        ObjectNode reset = command("RESET_RATE", "reset", "account-1", "RECEIVABLE");
        reset.put("expectedVersion", version("account-1"));
        reset.put("corridorObservationId", "reset-rate");
        reset.put("corridorRate", "0.30");
        reset.put("spread", "0");
        reset.put("developerAdjustmentDueDate", startDate.plusDays(45).toString());
        request("POST", PREFIX + "/commands", reset, 200);
        JsonNode lots = request("GET", PREFIX + "/developer-lots?businessDate=" + today + "&boundarySide=AFTER_EVENTS", null, 200);
        assertThat(lots.path("items").size()).isEqualTo(1);
        ObjectNode impairment = command("SET_IMPAIRMENT", "impair", "account-1", "RECEIVABLE");
        impairment.put("expectedVersion", version("account-1"));
        impairment.set("forecast", bookingCommands.get("account-1").get("riskForecast"));
        impairment.set("qualitativeFindingIds", json.value(List.of()));
        impairment.set("cureEvidenceIds", json.value(List.of()));
        // The provision is Finance's general rate; forecasts cannot set it on an account or a developer lot.
        assertThat(request("POST", PREFIX + "/commands", impairment, 409).path("code").asText()).isEqualTo("UNSUPPORTED_VERSION");
        assertThat(request("POST", PREFIX + "/commands", developerImpairment("close-lot", today.plusDays(365)), 409).path("code").asText())
                .isEqualTo("UNSUPPORTED_VERSION");
        moveDate(boundary);
        String period = boundary.minusDays(1).toString().substring(0, 7);
        ObjectNode close = command("CLOSE_PERIOD", "close-prepare", period, "PERIOD");
        close.remove("scope");
        close.put("phase", "PREPARE");
        close.put("periodId", period);
        close.put("boundaryDate", boundary.toString());
        close.put("eventWatermark", request("GET", PREFIX + "/capabilities", null, 200).path("currentEventWatermark").asText());
        close.put("sourceCutoffHash", "0".repeat(64));
        close.set("forecastIds", json.value(List.of("account-1-forecast", "rollback-forecast")));
        ObjectNode future = close.deepCopy();
        future.put("operationId", "future-close");
        future.put("idempotencyKey", "future-close");
        future.put("periodId", boundary.toString().substring(0, 7));
        future.put("subjectId", boundary.toString().substring(0, 7));
        future.put("boundaryDate", boundary.plusMonths(1).toString());
        assertThat(request("POST", PREFIX + "/commands", future, 409).path("code").asText()).isEqualTo("APPROVAL_SCOPE_CHANGED");
        // No forecast gates the close: every account carries one percent of what its cheques not yet due are worth
        // on the month's last day.
        JsonNode prepared = request("POST", PREFIX + "/commands", close, 200);
        JsonNode closedAt = request("GET",
                PREFIX + "/accounts/account-1/position?businessDate=" + boundary.minusDays(1) + "&boundarySide=AFTER_EVENTS", null, 200);
        JsonNode provisioned = request("GET", PREFIX + "/accounts/account-1", null, 200).path("position");
        assertThat(new BigInteger(provisioned.path("lossAllowanceMinor").asText()))
                .isEqualTo(CreditAndFunding.generalProvision(ReceivablesCatchUpCloseScenarios.notYetDueValue(closedAt)));
        ObjectNode historyAuthorization = json.object();
        historyAuthorization.put("authorizationId", "preparing-history");
        historyAuthorization.put("scopeHash", "0".repeat(64));
        historyAuthorization.put("approvedBy", "1");
        historyAuthorization.put("effectiveFrom", boundary.minusDays(1).toString());
        historyAuthorization.put("effectiveThrough", boundary.minusDays(1).toString());
        historyAuthorization.put("mode", "CORRECTION");
        historyAuthorization.remove(List.of("scope", "mode"));
        ObjectNode historicalCash = command("RECORD_CASH_MOVEMENT", "preparing-cash", "deal", "DEAL");
        historicalCash.put("executionMode", "CORRECTION");
        historicalCash.set("executionAuthorization", historyAuthorization);
        historicalCash.put("businessDate", boundary.minusDays(1).toString());
        historicalCash.set("source",
                json.value(Map.of("bankSourceId", "preparing-bank", "bankAccountReference", "test-bank", "verificationEvidenceId",
                        "verified", "valueDate", boundary.minusDays(1).toString(), "currency", "EGP", "amountMinor", "1", "direction",
                        "INCOMING", "allocations", List.of(Map.of("allocationId", "preparing-allocation", "kind", "RECEIPT_UNAPPLIED",
                                "dealId", "deal", "accountId", "account-1", "beneficiaryReferenceId", "financier", "amountMinor", "1")))));
        issueHistory(historicalCash);
        Map<String, Long> preparedCounts = counts();
        assertThat(request("POST", PREFIX + "/commands", historicalCash, 409).path("code").asText()).isEqualTo("PERIOD_CLOSED");
        assertThat(counts()).isEqualTo(preparedCounts);
        String watermark = prepared.path("eventWatermark").asText();
        JsonNode frozen = request("GET",
                PREFIX + "/controls?businessDate=" + boundary + "&boundarySide=BEFORE_EVENTS&eventWatermark=" + watermark, null, 200);
        for (JsonNode balance : frozen.path("balances")) {
            assertThat(balance.path("differenceMinor").asText()).isEqualTo("0");
        }
        // Three accounts of 100,000 each are open at the close, the payoff account among them.
        assertThat(frozen.path("nativeContractualOutstandingMinor").asText()).isEqualTo("300000");
        ObjectNode finalize = close.deepCopy();
        finalize.put("operationId", "close-finalize");
        finalize.put("idempotencyKey", "close-finalize");
        finalize.put("expectedVersion", "1");
        finalize.put("phase", "FINALIZE");
        finalize.put("eventWatermark", watermark);
        finalize.put("reconciliationId", "independent-test-reconciliation");
        request("POST", PREFIX + "/commands", finalize, 200);
        ObjectNode blocked = command("RESET_RATE", "closed-reset", "account-1", "RECEIVABLE");
        blocked.put("expectedVersion", version("account-1"));
        blocked.put("businessDate", boundary.minusDays(1).toString());
        blocked.put("corridorObservationId", "rate");
        blocked.put("corridorRate", "0.30");
        blocked.put("spread", "0");
        blocked.put("developerAdjustmentDueDate", startDate.plusDays(45).toString());
        assertThat(request("POST", PREFIX + "/commands", blocked, 409).path("code").asText()).isEqualTo("PERIOD_CLOSED");
        moveDate(boundary);
        recordReceipt("due-receipt", "account-1", "1");
        ObjectNode collect = command("COLLECT", "collect-one", "account-1", "RECEIVABLE");
        collect.put("expectedVersion", version("account-1"));
        ObjectNode allocation = json.object();
        allocation.put("allocationId", "collected-one");
        allocation.put("cashMovementId", "due-receipt");
        allocation.put("cashflowId", "account-1-0");
        allocation.put("installmentId", "account-1-0");
        allocation.put("instrumentId", "cheque-1");
        allocation.put("amountMinor", "1");
        collect.set("allocations", json.value(List.of(allocation)));
        JsonNode collected = request("POST", PREFIX + "/commands", collect, 200);
        assertThat(request("GET", PREFIX + "/accounts/account-1", null, 200).path("position").path("contractualOutstandingMinor").asText())
                .isEqualTo("99999");
        ObjectNode reverse = command("REVERSE_COLLECTION", "reverse-one", "account-1", "RECEIVABLE");
        reverse.put("expectedVersion", version("account-1"));
        reverse.put("originalOperationId", "collect-one");
        reverse.set("nativeTransactionId", collected.path("nativeTransactionIds").get(0));
        reverse.set("allocationIds", json.value(List.of("collected-one")));
        reverse.put("reasonCode", "bank-return");
        request("POST", PREFIX + "/commands", reverse, 200);
        assertThat(request("GET", PREFIX + "/accounts/account-1", null, 200).path("position").path("contractualOutstandingMinor").asText())
                .isEqualTo("100000");
        assertThat(request("GET", PREFIX + "/controls?businessDate=" + boundary + "&boundarySide=BEFORE_EVENTS&eventWatermark=" + watermark,
                null, 200)).isEqualTo(frozen);
        paymentInFullReleasesTheProvision();
    }

    /** Bought before the close, so the close gives it a provision; later scenarios never touch it. */
    private static final String PAYOFF_ACCOUNT = "payoff-account";

    /** Net debits to the loss allowance: what the ledger has released so far. The amount column is text. */
    private static final String RELEASED_PROVISION_SQL = "select coalesce(sum(case when side='DEBIT' then cast(amount_minor as decimal(30,0))"
            + " else -cast(amount_minor as decimal(30,0)) end),0) from m_mnzl_r_journal_line where semantic_account='lossAllowance'";

    /**
     * A provision never exceeds what the account still carries. Collecting the cheque that is due leaves the second
     * cheque carried, so the provision the close set stays for the next close. Settling that last cheque takes the
     * carrying amount to zero, so the provision is released in the same event: the position stays valid (net carrying
     * is never negative) and the payment posts.
     */
    private void paymentInFullReleasesTheProvision() throws Exception {
        String id = PAYOFF_ACCOUNT;
        JsonNode before = request("GET", PREFIX + "/accounts/" + id, null, 200).path("position");
        BigInteger provision = new BigInteger(before.path("lossAllowanceMinor").asText());
        assertThat(provision).isPositive();
        long released = queryLong(RELEASED_PROVISION_SQL);

        recordReceipt("payoff-first-receipt", id, "50000");
        ObjectNode collect = command("COLLECT", "payoff-first", id, "RECEIVABLE");
        collect.put("expectedVersion", version(id));
        ObjectNode allocation = json.object();
        allocation.put("allocationId", "payoff-first-collected");
        allocation.put("cashMovementId", "payoff-first-receipt");
        allocation.put("cashflowId", id + "-0");
        allocation.put("installmentId", id + "-0");
        allocation.put("instrumentId", "payoff-cheque");
        allocation.put("amountMinor", "50000");
        collect.set("allocations", json.value(List.of(allocation)));
        request("POST", PREFIX + "/commands", collect, 200);
        JsonNode carried = request("GET", PREFIX + "/accounts/" + id, null, 200).path("position");
        assertThat(carried.path("contractualOutstandingMinor").asText()).isEqualTo("50000");
        assertThat(carried.path("lossAllowanceMinor").asText()).isEqualTo(provision.toString());
        assertThat(queryLong(RELEASED_PROVISION_SQL)).isEqualTo(released);

        // The last cheque is not due yet, so it is settled, at exactly what is carried for it.
        String payoff = carried.path("grossPurchaseBasisMinor").asText();
        recordReceipt("payoff-settle-cash", id, payoff);
        ObjectNode settle = command("SETTLE_RECEIVABLE", "payoff-settle", id, "RECEIVABLE");
        settle.put("expectedVersion", version(id));
        settle.set("settlementSource",
                json.value(Map.of("kind", "BANK_CASH", "cashMovementId", "payoff-settle-cash", "closureReason", "VOLUNTARY_SETTLEMENT")));
        settle.set("allocationIds", json.value(List.of("payoff-settle-allocation")));
        settle.set("cashflowIds", json.value(List.of(id + "-1")));
        settle.put("payoffMinor", payoff);
        settle.put("acceptedCustomerTermsHash", "0".repeat(64));
        settle.put("settlementApprovalId", "payoff-settle-approval");
        JsonNode settled = request("POST", PREFIX + "/commands", settle, 200);

        JsonNode after = request("GET", PREFIX + "/accounts/" + id, null, 200).path("position");
        assertThat(after.path("contractualOutstandingMinor").asText()).isEqualTo("0");
        assertThat(after.path("lossAllowanceMinor").asText()).isEqualTo("0");
        assertThat(after.path("netCarryingMinor").asText()).isEqualTo("0");
        // The journal released exactly the provision the account carried.
        assertThat(queryLong(RELEASED_PROVISION_SQL) - released).isEqualTo(provision.longValueExact());
        JsonNode controls = request("GET", PREFIX + "/controls?businessDate=" + today + "&boundarySide=AFTER_EVENTS", null, 200);
        for (JsonNode balance : controls.path("balances")) {
            assertThat(balance.path("differenceMinor").asText()).isEqualTo("0");
        }
        // Sending the settlement again changes nothing.
        Map<String, Long> counts = counts();
        assertThat(request("POST", PREFIX + "/commands", settle, 200)).isEqualTo(settled);
        assertThat(counts()).isEqualTo(counts);
    }

    private ObjectNode developerImpairment(String id, LocalDate validThrough) throws Exception {
        JsonNode lot = request("GET", PREFIX + "/developer-lots", null, 200).path("items").get(0);
        ObjectNode forecast = bookingCommands.get("account-1").path("riskForecast").deepCopy();
        forecast.put("forecastId", id);
        forecast.put("asOfDate", today.toString());
        forecast.put("validThroughDate", validThrough.toString());
        forecast.put("stage", "STAGE_2");
        ((ObjectNode) forecast.path("scenarios").get(0)).set("recoveries", json.value(List.of()));
        forecast.remove("contentHash");
        forecast.put("contentHash", json.hash(forecast));
        ObjectNode impairment = command("SET_DEVELOPER_IMPAIRMENT", id, "account-1", "RECEIVABLE");
        impairment.put("expectedVersion", version("account-1"));
        impairment.set("lotId", lot.get("lotId"));
        impairment.put("expectedCarryingMinor", Long.toString(lot.path("outstandingMinor").asLong() + lot.path("settledMinor").asLong()));
        impairment.set("expectedAnnualNominalRate", lot.get("annualNominalRate"));
        impairment.set("forecast", forecast);
        return impairment;
    }

    void recordReceipt(String operation, String account, String amount) throws Exception {
        request("POST", PREFIX + "/commands", receiptCommand(operation, account, amount), 200);
    }

    ObjectNode receiptCommand(String operation, String account, String amount) {
        ObjectNode cash = command("RECORD_CASH_MOVEMENT", operation, "deal", "DEAL");
        ObjectNode source = json.object();
        source.put("bankSourceId", operation + "-bank");
        source.put("bankAccountReference", "test-bank");
        source.put("verificationEvidenceId", "verified");
        source.put("valueDate", today.toString());
        source.put("currency", "EGP");
        source.put("amountMinor", amount);
        source.put("direction", "INCOMING");
        ObjectNode allocation = json.object();
        allocation.put("allocationId", operation + "-allocation");
        allocation.put("kind", "RECEIPT_UNAPPLIED");
        allocation.put("dealId", "deal");
        allocation.put("accountId", account);
        allocation.put("beneficiaryReferenceId", "financier");
        allocation.put("amountMinor", amount);
        source.set("allocations", json.value(List.of(allocation)));
        cash.set("source", source);
        return cash;
    }
}
