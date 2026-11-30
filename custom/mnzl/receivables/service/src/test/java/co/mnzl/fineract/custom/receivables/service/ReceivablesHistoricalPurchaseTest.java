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
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import co.mnzl.fineract.custom.receivables.service.ReceivablesLedger.Line;
import co.mnzl.fineract.receivables.math.ReceivablesMath.Position;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class ReceivablesHistoricalPurchaseTest {

    @Test
    void closeSetsTheGeneralProvisionWithoutWaitingForARiskAssessment() throws Exception {
        var store = mock(ReceivablesStore.class);
        var measurement = mock(ReceivablesMeasurement.class);
        var json = new ReceivablesJson();
        var accounts = spy(new ReceivablesAccountCommands(store, json, measurement, null, null, null, null));
        var e = new ReceivablesExecution(json.object().put("operationId", "close").put("businessDate", "2026-10-01"), "scope", Map.of());
        Map<String, Object> pending = Map.of("record_key", "account", "external_id", "account", "deal_id", "deal", "face_minor",
                "5819266500", "allowance_minor", "0", "risk_assessment_status", "PENDING");
        when(store.require("account", "account")).thenReturn(pending);
        doNothing().when(accounts).accrue(e, pending);
        // Crown's September close: carrying 38,036,162.34 holds a 380,361.62 provision.
        when(measurement.position(pending, e.date)).thenReturn(new Position(e.date, new BigInteger("5819266500"),
                new BigInteger("5819266500"), BigInteger.ZERO, new BigInteger("3803616234"), new BigInteger("3803616234"),
                new BigInteger("2015650266"), BigInteger.ZERO, 0, BigDecimal.ZERO, BigDecimal.ZERO, List.of()));
        accounts.closeAccrue(e, pending);
        assertThat(e.lines).extracting(Line::accountKey, Line::side, Line::amountMinor).containsExactly(
                tuple("impairmentExpense", "DEBIT", new BigInteger("38036162")),
                tuple("lossAllowance", "CREDIT", new BigInteger("38036162")));
        verify(store).update("account", "account", Map.of("allowance_minor", "38036162"));
    }

    @Test
    void closeReleasesTheProvisionOfASettledAccount() throws Exception {
        var store = mock(ReceivablesStore.class);
        var json = new ReceivablesJson();
        var accounts = spy(new ReceivablesAccountCommands(store, json, null, null, null, null, null));
        var e = new ReceivablesExecution(json.object().put("operationId", "close").put("businessDate", "2026-10-01"), "scope", Map.of());
        Map<String, Object> settled = Map.of("record_key", "account", "external_id", "account", "deal_id", "deal", "face_minor", "0",
                "allowance_minor", "500");
        when(store.require("account", "account")).thenReturn(settled);
        doNothing().when(accounts).accrue(e, settled);
        accounts.closeAccrue(e, settled);
        assertThat(e.lines).extracting(Line::accountKey, Line::side, Line::amountMinor).containsExactly(
                tuple("lossAllowance", "DEBIT", BigInteger.valueOf(500)), tuple("impairmentExpense", "CREDIT", BigInteger.valueOf(500)));
        verify(store).update("account", "account", Map.of("allowance_minor", "0"));
    }

    @Test
    void aPaymentInFullReleasesTheProvisionAtOnce() throws Exception {
        var store = mock(ReceivablesStore.class);
        var json = new ReceivablesJson();
        var accounts = new ReceivablesAccountCommands(store, json, null, null, null, null, null);
        var e = new ReceivablesExecution(json.object().put("operationId", "collect").put("businessDate", "2026-10-15"), "scope", Map.of());
        Map<String, Object> provisioned = Map.of("record_key", "account", "external_id", "account", "deal_id", "deal", "allowance_minor",
                "500");
        // Nothing is carried once the last cheque is paid, so the position can report a net carrying amount of zero.
        accounts.releaseProvisionAbove(e, provisioned, BigInteger.ZERO);
        assertThat(e.lines).extracting(Line::accountKey, Line::side, Line::amountMinor).containsExactly(
                tuple("lossAllowance", "DEBIT", BigInteger.valueOf(500)), tuple("impairmentExpense", "CREDIT", BigInteger.valueOf(500)));
        verify(store).update("account", "account", Map.of("allowance_minor", "0"));
    }

    @Test
    void aPaymentThatLeavesLessThanTheProvisionReleasesTheDifference() throws Exception {
        var store = mock(ReceivablesStore.class);
        var json = new ReceivablesJson();
        var accounts = new ReceivablesAccountCommands(store, json, null, null, null, null, null);
        var e = new ReceivablesExecution(json.object().put("operationId", "collect").put("businessDate", "2026-10-15"), "scope", Map.of());
        Map<String, Object> provisioned = Map.of("record_key", "account", "external_id", "account", "deal_id", "deal", "allowance_minor",
                "500");
        accounts.releaseProvisionAbove(e, provisioned, BigInteger.valueOf(300));
        assertThat(e.lines).extracting(Line::accountKey, Line::side, Line::amountMinor).containsExactly(
                tuple("lossAllowance", "DEBIT", BigInteger.valueOf(200)), tuple("impairmentExpense", "CREDIT", BigInteger.valueOf(200)));
        verify(store).update("account", "account", Map.of("allowance_minor", "300"));
    }

    @Test
    void anOrdinaryPaymentLeavesTheProvisionForTheNextClose() throws Exception {
        var store = mock(ReceivablesStore.class);
        var json = new ReceivablesJson();
        var accounts = new ReceivablesAccountCommands(store, json, null, null, null, null, null);
        var e = new ReceivablesExecution(json.object().put("operationId", "collect").put("businessDate", "2026-10-15"), "scope", Map.of());
        Map<String, Object> provisioned = Map.of("record_key", "account", "external_id", "account", "deal_id", "deal", "allowance_minor",
                "500");
        accounts.releaseProvisionAbove(e, provisioned, BigInteger.valueOf(40000));
        assertThat(e.lines).isEmpty();
        verify(store, org.mockito.Mockito.never()).update(org.mockito.ArgumentMatchers.anyString(),
                org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.anyMap());
    }

    @Test
    void forecastsCannotSetTheProvision() {
        var accounts = new ReceivablesAccountCommands(null, null, null, null, null, null, null);
        assertThatThrownBy(() -> accounts.impair(null)).isInstanceOf(ReceivablesException.class).hasMessage("UNSUPPORTED_VERSION");
        assertThatThrownBy(() -> new ReceivablesCashCommands(null, null, null).impairDeveloper(null))
                .isInstanceOf(ReceivablesException.class).hasMessage("UNSUPPORTED_VERSION");
    }

    @Test
    void historicalCommandRequiresExplicitSingleOperatorAcknowledgmentWithoutSyntheticEvidence() throws Exception {
        var json = new ReceivablesJson();
        var command = json
                .read("""
                        {"commandType":"BOOK_HISTORICAL_PURCHASE","executionMode":"CURRENT","executionAuthorization":null,
                        "accountMappingRevisionId":"map","operationId":"book","idempotencyKey":"book","expectedVersion":"0",
                        "businessDate":"2026-09-06","basisHash":"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
                        "scope":{"developerOrganizationId":"developer"},
                        "subjectId":"account","subjectKind":"RECEIVABLE","affectedAccountVersions":[],
                        "executionScopeHash":"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
                        "actorId":"employee","approverIds":[],"approvalEvidenceIds":[],"accountId":"account","dealId":"deal","customerReferenceId":"customer",
                        "acquisition":{"id":"acquisition","developerReferenceId":"developer","sourceReferenceId":"record","effectiveDate":"2026-09-06"},
                        "basis":{"calculationVersion":"EG_RECEIVABLES_ACT360_DAILY_V1","productPolicyCode":"EG_RECEIVABLES_V1","schemaVersion":"1","policyRevisionId":"policy","calculatorBuild":"build",
                        "settlementDate":"2026-09-06","corridorObservationId":"historical-rate","corridorRate":"0.2","spread":"0.021","feeRate":"0.01","sourceVersion":"1",
                        "sourceHash":"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa","acceptedAccountPrices":[],
                        "cashflows":[{"cashflowId":"flow","receivableId":"account","installmentId":"installment","dueDate":"2027-01-01","amountMinor":"10000","currency":"EGP","scheduleVersionId":"schedule"}]},
                        "acknowledgment":{"recordId":"record","sourceHash":"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
                        "basisHash":"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa","actorId":"employee","reason":"Completed acquisition recorded from source files"}}
                        """);
        assertThat(json.validate("financialCommand", json.write(command))).isEqualTo(command);
        var invalid = (com.fasterxml.jackson.databind.node.ObjectNode) command.deepCopy();
        invalid.putArray("approverIds").add("invented-checker");
        assertThatThrownBy(() -> json.validate("financialCommand", json.write(invalid))).isInstanceOf(ReceivablesException.class);
        invalid.putArray("approverIds");
        invalid.putObject("riskForecast");
        assertThatThrownBy(() -> json.validate("financialCommand", json.write(invalid))).isInstanceOf(ReceivablesException.class);
    }

    @Test
    void optionalDisplayNameLabelsTheClientWhileTheReferenceStaysTheKey() throws Exception {
        var json = new ReceivablesJson();
        var command = json.object().put("operationId", "book").put("businessDate", "2026-09-06").put("customerReferenceId",
                "sha256:customer");
        var e = new ReceivablesExecution(command, "scope", Map.of("office_id", 1L));
        String externalId = "R" + ReceivablesStore.key("scope", "customer", "sha256:customer");

        var unnamed = ReceivablesAccountCommands.clientIdentity(e, "sha256:customer",
                ReceivablesJson.optionalText(command, "customerDisplayName"));
        assertThat(unnamed.displayName()).isEqualTo("sha256:customer");
        assertThat(unnamed.externalId()).isEqualTo(externalId);
        assertThat(unnamed.officeId()).isEqualTo(1L);

        command.put("customerDisplayName", "Palm Hills Buyer");
        var named = ReceivablesAccountCommands.clientIdentity(e, "sha256:customer",
                ReceivablesJson.optionalText(command, "customerDisplayName"));
        assertThat(named.displayName()).isEqualTo("Palm Hills Buyer");
        assertThat(named.externalId()).isEqualTo(externalId);

        command.remove("customerDisplayName");
        assertThat(ReceivablesJson.optionalText(command, "customerDisplayName")).isNull();
        // A present property must carry a usable name: null and blank are data errors, not fallbacks.
        command.put("customerDisplayName", "   ");
        assertThatThrownBy(() -> ReceivablesJson.optionalText(command, "customerDisplayName")).isInstanceOf(ReceivablesException.class)
                .hasMessage("INVALID_DATA");
        command.putNull("customerDisplayName");
        assertThatThrownBy(() -> ReceivablesJson.optionalText(command, "customerDisplayName")).isInstanceOf(ReceivablesException.class)
                .hasMessage("INVALID_DATA");
        command.put("customerDisplayName", 7);
        assertThatThrownBy(() -> ReceivablesJson.optionalText(command, "customerDisplayName")).isInstanceOf(ReceivablesException.class)
                .hasMessage("INVALID_DATA");
    }

    @Test
    void purchaseCommandsAcceptOnlyAWellFormedDisplayName() throws Exception {
        var json = new ReceivablesJson();
        for (String commandType : List.of("BOOK_PURCHASE", "BOOK_HISTORICAL_PURCHASE")) {
            var command = (com.fasterxml.jackson.databind.node.ObjectNode) json.read(purchaseCommand(commandType));
            assertThat(json.validate("financialCommand", json.write(command))).isEqualTo(command);
            command.put("customerDisplayName", "احمد محمد حسن");
            assertThat(json.validate("financialCommand", json.write(command))).isEqualTo(command);
            // The native client name columns hold 160 characters.
            command.put("customerDisplayName", "x".repeat(160));
            assertThat(json.validate("financialCommand", json.write(command))).isEqualTo(command);
            for (String rejected : List.of("", "line\nbreak", "x".repeat(161))) {
                command.put("customerDisplayName", rejected);
                assertThatThrownBy(() -> json.validate("financialCommand", json.write(command))).isInstanceOf(ReceivablesException.class);
            }
            command.putNull("customerDisplayName");
            assertThatThrownBy(() -> json.validate("financialCommand", json.write(command))).isInstanceOf(ReceivablesException.class);
            command.put("customerDisplayName", "Valid Name");
            command.put("customerNickname", "unknown");
            assertThatThrownBy(() -> json.validate("financialCommand", json.write(command))).isInstanceOf(ReceivablesException.class);
        }
        var substitute = (com.fasterxml.jackson.databind.node.ObjectNode) json.read(purchaseCommand("BOOK_PURCHASE"));
        substitute.put("customerDisplayName", "Valid Name");
        substitute.put("commandType", "SUBSTITUTE_RECEIVABLE");
        assertThatThrownBy(() -> json.validate("financialCommand", json.write(substitute))).isInstanceOf(ReceivablesException.class);
    }

    private static String purchaseCommand(String commandType) {
        String basis = """
                "basis":{"calculationVersion":"EG_RECEIVABLES_ACT360_DAILY_V1","productPolicyCode":"EG_RECEIVABLES_V1","schemaVersion":"1","policyRevisionId":"policy","calculatorBuild":"build",
                "settlementDate":"2026-09-06","corridorObservationId":"rate","corridorRate":"0.2","spread":"0.021","feeRate":"0.01","sourceVersion":"1",
                "sourceHash":"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa","acceptedAccountPrices":[],
                "cashflows":[{"cashflowId":"flow","receivableId":"account","installmentId":"installment","dueDate":"2027-01-01","amountMinor":"10000","currency":"EGP","scheduleVersionId":"schedule"}]}""";
        String context = """
                "accountMappingRevisionId":"map","operationId":"book","idempotencyKey":"book","expectedVersion":"0",
                "businessDate":"2026-09-06","basisHash":"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
                "scope":{"developerOrganizationId":"developer"},
                "subjectId":"account","subjectKind":"RECEIVABLE","affectedAccountVersions":[],
                "executionScopeHash":"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa","actorId":"employee",
                "accountId":"account","dealId":"deal","customerReferenceId":"customer",
                "acquisition":{"id":"acquisition","developerReferenceId":"developer","sourceReferenceId":"record","effectiveDate":"2026-09-06"},""";
        if (commandType.equals("BOOK_HISTORICAL_PURCHASE")) {
            return "{\"commandType\":\"BOOK_HISTORICAL_PURCHASE\",\"executionMode\":\"CURRENT\",\"executionAuthorization\":null," + context
                    + "\"approverIds\":[],\"approvalEvidenceIds\":[]," + basis + ","
                    + "\"acknowledgment\":{\"recordId\":\"record\",\"sourceHash\":\"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa\","
                    + "\"basisHash\":\"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa\",\"actorId\":\"employee\",\"reason\":\"Recorded\"}}";
        }
        return "{\"commandType\":\"BOOK_PURCHASE\",\"executionMode\":\"CURRENT\",\"executionAuthorization\":null," + context
                + "\"approverIds\":[\"checker\"],\"approvalEvidenceIds\":[\"evidence\"],\"acquisitionClearingAllocationIds\":[\"advance\"],"
                + basis + ",\"riskForecast\":{\"forecastId\":\"forecast\",\"forecastVersion\":\"1\",\"asOfDate\":\"2026-09-06\","
                + "\"validThroughDate\":\"2027-09-06\",\"stage\":\"STAGE_1\",\"contentHash\":\"" + "0".repeat(64) + "\","
                + "\"scenarios\":[{\"scenarioId\":\"contractual\",\"probability\":\"1\",\"defaultDate\":null,"
                + "\"recoveries\":[{\"sourceCashflowId\":\"flow\",\"date\":\"2027-01-01\",\"amountMinor\":\"10000\",\"payer\":\"BORROWER\"}]}]}}";
    }
}
