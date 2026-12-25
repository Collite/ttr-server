// SPDX-License-Identifier: Apache-2.0
package org.tatrman.translate.grpc

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldNotBeEmpty
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotBeEmpty
import org.tatrman.plan.v1.SchemaCode
import org.tatrman.translate.model.BootFixtureModel
import org.tatrman.translate.model.StaticModelHandleProvider
import org.tatrman.translate.v1.Language
import org.tatrman.translate.v1.ParseRequest
import org.tatrman.translate.v1.SqlDialect
import org.tatrman.translate.v1.TranslateRequest

/**
 * A caller's SQL can only read: a plan has no node for a statement that writes, so no such statement gets a plan or a
 * text in another dialect. The callers of this service rely on it.
 */
class WritingStatementSpec :
    StringSpec({
        val service = TranslatorServiceImpl(StaticModelHandleProvider(BootFixtureModel.handle()))

        suspend fun parse(sql: String) =
            service.parseToRelNode(
                ParseRequest
                    .newBuilder()
                    .setSource(sql)
                    .setSourceLanguage(Language.SQL)
                    .setTargetSchema(SchemaCode.DB)
                    .build(),
            )

        suspend fun translate(sql: String) =
            service.translate(
                TranslateRequest
                    .newBuilder()
                    .setSource(sql)
                    .setSourceLanguage(Language.SQL)
                    .setTargetLanguage(Language.SQL)
                    .setTargetDialect(SqlDialect.POSTGRESQL)
                    .setTargetSchema(SchemaCode.DB)
                    .build(),
            )

        "a reading statement gets both" {
            val sql = "SELECT id, name FROM customer"
            parse(sql).hasPlan() shouldBe true
            translate(sql).output.shouldNotBeEmpty()
        }

        for (sql in listOf(
            "INSERT INTO customer (id, name) VALUES (1, 'a')",
            "INSERT INTO customer SELECT * FROM customer",
            "UPDATE customer SET name = 'a' WHERE id = 1",
            "DELETE FROM customer WHERE id = 1",
            "MERGE INTO customer t USING customer s ON t.id = s.id WHEN MATCHED THEN UPDATE SET name = 'x'",
            "DROP TABLE customer",
            "TRUNCATE TABLE customer",
            "SELECT id FROM customer; DELETE FROM customer",
            "WITH d AS (DELETE FROM customer RETURNING id) SELECT id FROM d",
            "SELECT id INTO copy FROM customer",
            "CALL p()",
            "EXPLAIN PLAN FOR DELETE FROM customer",
        )) {
            "neither a plan nor a text: $sql" {
                val parsed = parse(sql)
                withClue(parsed.messagesList) { parsed.hasPlan() shouldBe false }
                parsed.messagesList.shouldNotBeEmpty()
                translate(sql).output shouldBe ""
            }
        }
    })
