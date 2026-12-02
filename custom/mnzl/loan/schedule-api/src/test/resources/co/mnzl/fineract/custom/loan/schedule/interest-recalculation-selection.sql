--
-- Licensed to the Apache Software Foundation (ASF) under one
-- or more contributor license agreements. See the NOTICE file
-- distributed with this work for additional information
-- regarding copyright ownership. The ASF licenses this file
-- to you under the Apache License, Version 2.0 (the
-- "License"); you may not use this file except in compliance
-- with the License. You may obtain a copy of the License at
--
-- http://www.apache.org/licenses/LICENSE-2.0
--
-- Unless required by applicable law or agreed to in writing,
-- software distributed under the License is distributed on an
-- "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
-- KIND, either express or implied. See the License for the
-- specific language governing permissions and limitations
-- under the License.
--

-- Only the columns job 17's loan selection touches; types follow the Liquibase changelogs.
CREATE TABLE m_office (id BIGINT PRIMARY KEY, hierarchy VARCHAR(100));
CREATE TABLE m_client (id BIGINT PRIMARY KEY, office_id BIGINT NOT NULL);
CREATE TABLE m_loan (
    id BIGINT PRIMARY KEY,
    client_id BIGINT,
    product_id BIGINT NOT NULL,
    loan_status_id SMALLINT NOT NULL,
    is_npa BOOLEAN NOT NULL,
    is_charged_off BOOLEAN NOT NULL,
    interest_recalculation_enabled BOOLEAN NOT NULL,
    interest_recalcualated_on DATE,
    disbursedon_date DATE
);
CREATE TABLE m_loan_repayment_schedule (id BIGINT PRIMARY KEY, loan_id BIGINT NOT NULL, duedate DATE, completed_derived BOOLEAN NOT NULL);
CREATE TABLE m_loan_disbursement_detail (
    id BIGINT PRIMARY KEY,
    loan_id BIGINT NOT NULL,
    expected_disburse_date DATE,
    disbursedon_date DATE,
    is_reversed BOOLEAN NOT NULL
);
CREATE TABLE m_loan_recalculation_details (id BIGINT PRIMARY KEY, loan_id BIGINT NOT NULL, disallow_interest_calc_on_past_due BOOLEAN NOT NULL);
CREATE TABLE m_product_loan_floating_rates (id BIGINT PRIMARY KEY, loan_product_id BIGINT NOT NULL, floating_rates_id BIGINT NOT NULL);
CREATE TABLE m_floating_rates (id BIGINT PRIMARY KEY, is_base_lending_rate BOOLEAN NOT NULL, is_active BOOLEAN NOT NULL);
CREATE TABLE m_floating_rates_periods (
    id BIGINT PRIMARY KEY,
    floating_rates_id BIGINT NOT NULL,
    from_date DATE NOT NULL,
    is_differential_to_base_lending_rate BOOLEAN NOT NULL,
    is_active BOOLEAN NOT NULL,
    created_date TIMESTAMP
);
CREATE TABLE m_loan_reschedule_request (id BIGINT PRIMARY KEY, loan_id BIGINT NOT NULL);

-- Business date 2025-06-01. Products 1 (fixed-rate when listed) and 2 share floating rate 1, whose new period starts
-- 2025-05-15, after every loan's disbursement.
INSERT INTO m_office VALUES (1, '.');
INSERT INTO m_client VALUES (1, 1);
INSERT INTO m_floating_rates VALUES (1, FALSE, TRUE);
INSERT INTO m_floating_rates_periods VALUES (1, 1, DATE '2025-05-15', FALSE, TRUE, TIMESTAMP '2025-05-14 10:00:00');
INSERT INTO m_product_loan_floating_rates VALUES (1, 1, 1), (2, 2, 1);

-- 101: product 1, selected only by the floating-repricing branch.
INSERT INTO m_loan VALUES (101, 1, 1, 300, FALSE, FALSE, FALSE, NULL, DATE '2025-01-01');
INSERT INTO m_loan_repayment_schedule VALUES (1, 101, DATE '2025-07-01', FALSE);
-- 102: product 1, interest recalculation on and an installment overdue since 2025-05-01 (the overdue branch).
INSERT INTO m_loan VALUES (102, 1, 1, 300, FALSE, FALSE, TRUE, DATE '2025-05-01', DATE '2025-01-01');
INSERT INTO m_loan_repayment_schedule VALUES (2, 102, DATE '2025-05-01', FALSE);
INSERT INTO m_loan_recalculation_details VALUES (1, 102, FALSE);
-- 103: product 2, selected only by the floating-repricing branch.
INSERT INTO m_loan VALUES (103, 1, 2, 300, FALSE, FALSE, FALSE, NULL, DATE '2025-01-01');
INSERT INTO m_loan_repayment_schedule VALUES (3, 103, DATE '2025-07-01', FALSE);
