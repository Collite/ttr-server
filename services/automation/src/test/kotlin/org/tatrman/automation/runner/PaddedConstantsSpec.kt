// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.runner

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe

class PaddedConstantsSpec :
    StringSpec({
        for ((sql, found) in listOf(
            "SELECT (p.c1 = 'open  ') IS TRUE" to "open  ",
            "SELECT 'open ' = p.c1" to "open ",
            "SELECT p.c1 <> 'open '" to "open ",
            "SELECT p.c1 = ' '" to " ",
            "SELECT p.c1 = 'a' OR p.c1 = 'it''s '" to "it's ",
            "SELECT p.c1 IN ('a', 'b ', 'c')" to "b ",
            "SELECT p.c1 NOT IN ('b ')" to "b ",
            "SELECT p.c1 IN (lower('b '), 'c ')" to "c ",
            "SELECT p.c1 = 'open'" to null,
            "SELECT p.c1 = ' open'" to null,
            // A part of a longer text, as a reason has it, and what only looks like a comparison.
            "SELECT 'owed: ' || p.c1, CAST('owed ' AS TEXT)" to null,
            "SELECT p.c1 = 'owed ' || p.c2, p.c1 || ' owed ' = p.c2" to null,
            "SELECT '{\"test\":\"= ''open ''\"}' || p.c1" to null,
            "SELECT concat_ws(', ', 'a ', 'b '), replace(p.c1, 'b ', '')" to null,
            "SELECT p.\"x = 'open '\", 1 -- p.c1 = 'open '\n, 2 /* p.c1 = 'open ' */" to null,
            "SELECT CASE p.c1 WHEN 1 THEN 'a ' ELSE 'b ' END" to null,
        )) {
            "in $sql" { PaddedConstants.first(sql) shouldBe found }
        }
    })
