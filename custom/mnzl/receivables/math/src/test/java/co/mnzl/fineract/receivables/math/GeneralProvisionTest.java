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

import static co.mnzl.fineract.receivables.math.CreditAndFunding.generalProvision;
import static co.mnzl.fineract.receivables.math.CreditAndFunding.provisionAbove;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.math.BigInteger;
import org.junit.jupiter.api.Test;

/** Finance's portfolio workbook: the provision is ROUND(carrying x 1%, 2) at each month end. */
class GeneralProvisionTest {

    @Test
    void matchesTheWorkbookProvisionAtEachMonthEnd() {
        // Crown_Portfolio_v3, Provision tab: carrying (FV - deferred) and its provision.
        assertEquals(new BigInteger("38036162"), generalProvision(new BigInteger("3803616234")));
        assertEquals(new BigInteger("38766717"), generalProvision(new BigInteger("3876671681")));
        assertEquals(new BigInteger("39628860"), generalProvision(new BigInteger("3962885963")));
    }

    @Test
    void roundsHalfAPiastreUp() {
        assertEquals(BigInteger.ONE, generalProvision(BigInteger.valueOf(50)));
        assertEquals(BigInteger.ZERO, generalProvision(BigInteger.valueOf(49)));
        assertEquals(BigInteger.ZERO, generalProvision(BigInteger.ZERO));
    }

    @Test
    void refusesANegativeCarrying() {
        assertThrows(IllegalArgumentException.class, () -> generalProvision(BigInteger.valueOf(-1)));
    }

    @Test
    void aProvisionNeverExceedsWhatTheAccountStillCarries() {
        // Paid in full: nothing is carried, so the whole provision is released.
        assertEquals(BigInteger.valueOf(500), provisionAbove(BigInteger.valueOf(500), BigInteger.ZERO));
        // A payment that leaves less than the provision releases only the difference.
        assertEquals(BigInteger.valueOf(200), provisionAbove(BigInteger.valueOf(500), BigInteger.valueOf(300)));
        // An ordinary payment leaves the provision for the next close.
        assertEquals(BigInteger.ZERO, provisionAbove(BigInteger.valueOf(500), BigInteger.valueOf(500)));
        assertEquals(BigInteger.ZERO, provisionAbove(BigInteger.valueOf(500), BigInteger.valueOf(40000)));
        assertThrows(IllegalArgumentException.class, () -> provisionAbove(BigInteger.valueOf(-1), BigInteger.ZERO));
        assertThrows(IllegalArgumentException.class, () -> provisionAbove(BigInteger.ZERO, BigInteger.valueOf(-1)));
    }
}
