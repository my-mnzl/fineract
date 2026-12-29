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
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.time.LocalDate;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.apache.fineract.infrastructure.businessdate.domain.BusinessDateType;
import org.apache.fineract.infrastructure.core.service.ThreadLocalContextUtil;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;

/** A close books the accounts still behind its boundary, leaves the ones at or past it, and says how many it left. */
class ReceivablesCloseCommandsTest {

    private static final LocalDate BOUNDARY = LocalDate.of(2030, 2, 1);
    private static final String SCOPE = "scope";

    private final ReceivablesJson json = new ReceivablesJson();
    private final ReceivablesStore store = mock(ReceivablesStore.class);
    private final JdbcTemplate jdbc = mock(JdbcTemplate.class);
    private final ReceivablesAccountCommands accounts = mock(ReceivablesAccountCommands.class);
    private final ReceivablesCashCommands cash = mock(ReceivablesCashCommands.class);
    private final ReceivablesReadService reads = mock(ReceivablesReadService.class);
    private final ReceivablesCloseCommands close = new ReceivablesCloseCommands(store, json, accounts, cash, reads);
    private final ListAppender<ILoggingEvent> logged = new ListAppender<>();
    // By name: the logger under test is the close's own, not this test's.
    private final Logger logger = (Logger) LoggerFactory.getLogger(ReceivablesCloseCommands.class.getName());

    ReceivablesCloseCommandsTest() throws Exception {
        // The schema reader behind ReceivablesJson declares that it may fail to load.
    }

    @BeforeEach
    void setUp() {
        ThreadLocalContextUtil.setBusinessDates(new HashMap<>(
                Map.of(BusinessDateType.BUSINESS_DATE, BOUNDARY.plusDays(40), BusinessDateType.COB_DATE, BOUNDARY.plusDays(39))));
        when(store.jdbc()).thenReturn(jdbc);
        // The month is not closed yet. (A mocked Map answer is an empty map, which would read as a period on file.)
        when(store.find(eq("period"), anyString())).thenReturn(null);
        logged.start();
        logger.addAppender(logged);
    }

    @AfterEach
    void tearDown() {
        logger.detachAppender(logged);
        ThreadLocalContextUtil.reset();
    }

    @Test
    void booksTheAccountsBehindTheBoundaryAndLeavesTheOnesAtOrPastIt() {
        var behind = account("behind", BOUNDARY.minusDays(20));
        var onTheDay = account("on-the-day", BOUNDARY);
        var ahead = account("ahead", BOUNDARY.plusDays(3));
        when(store.scoped("account", SCOPE)).thenReturn(List.of(behind, onTheDay, ahead));
        when(jdbc.queryForObject(anyString(), eq(Long.class), any(), any())).thenReturn(0L);
        when(reads.executionWatermark(any())).thenReturn(8L);
        ReceivablesExecution execution = prepare();

        close.close(execution);

        verify(accounts).closeAccrue(execution, behind);
        // Something already happened on it on the first of the next month, which booked its month with it.
        verify(accounts, never()).closeAccrue(execution, onTheDay);
        verify(accounts, never()).closeAccrue(execution, ahead);
        assertThat(execution.accountsPastBoundary).isEqualTo(2);
        // Dated the first of the next month, but everything is measured on the month's last day, at its end.
        assertThat(execution.date).isEqualTo(BOUNDARY);
        assertThat(execution.measuredOn()).isEqualTo(BOUNDARY.minusDays(1));
        assertThat(execution.measuredSide()).isEqualTo("AFTER_EVENTS");
        verify(store).insert(eq("period"), anyString(), anyMap());

        // Once the prepare stands, one line says how many accounts it booked and how many it left alone.
        execution.accountKeys.add("behind-key");
        when(reads.executionControls(execution, 9L)).thenReturn(json.read("{\"balances\":[{\"differenceMinor\":\"0\"}]}"));
        close.afterEvent(execution, 9L);
        assertThat(logged.list).extracting(ILoggingEvent::getFormattedMessage)
                .containsExactly("MNZL receivables period close prepared operationId=close-prepare period=2030-01 boundary=2030-02-01 "
                        + "bookedAccounts=1 skippedAccounts=2");
    }

    @Test
    void refusesAMonthBeforeOneAlreadyClosed() {
        when(jdbc.queryForObject(anyString(), eq(Long.class), any(), any())).thenReturn(1L);
        ReceivablesExecution execution = prepare();

        assertThatThrownBy(() -> close.close(execution)).isInstanceOfSatisfying(ReceivablesException.class,
                refused -> assertThat(refused.code()).isEqualTo("PERIOD_CLOSED"));
        verify(accounts, never()).closeAccrue(any(), any());
        verify(store, never()).insert(eq("period"), anyString(), anyMap());
        assertThat(logged.list).isEmpty();
    }

    @Test
    void doesNotReportAPrepareWhoseBookDoesNotBalance() {
        ReceivablesExecution execution = prepare();
        when(reads.executionControls(execution, 9L)).thenReturn(json.read("{\"balances\":[{\"differenceMinor\":\"5\"}]}"));

        assertThatThrownBy(() -> close.afterEvent(execution, 9L)).isInstanceOfSatisfying(ReceivablesException.class,
                refused -> assertThat(refused.code()).isEqualTo("JOURNAL_MISMATCH"));
        assertThat(logged.list).isEmpty();
    }

    private Map<String, Object> account(String id, LocalDate lastEffective) {
        Map<String, Object> account = new LinkedHashMap<>();
        account.put("record_key", id + "-key");
        account.put("external_id", id);
        account.put("face_minor", "100000");
        account.put("allowance_minor", "0");
        account.put("activation_date", BOUNDARY.minusDays(25).toString());
        account.put("last_effective_date", lastEffective.toString());
        return account;
    }

    private ReceivablesExecution prepare() {
        ObjectNode command = json.object().put("commandType", "CLOSE_PERIOD").put("phase", "PREPARE").put("executionMode", "CURRENT")
                .put("operationId", "close-prepare").put("businessDate", BOUNDARY.plusDays(40).toString()).put("periodId", "2030-01")
                .put("boundaryDate", BOUNDARY.toString()).put("eventWatermark", "8").put("sourceCutoffHash", "0".repeat(64));
        return new ReceivablesExecution(command, SCOPE, Map.of());
    }
}
