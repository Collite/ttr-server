// SPDX-License-Identifier: Apache-2.0
package org.tatrman.charon.endpoints

import io.kotest.assertions.nondeterministic.eventually
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.longs.shouldBeInRange
import io.kotest.matchers.longs.shouldBeLessThan
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import io.lettuce.core.RedisClient
import io.lettuce.core.RedisCommandExecutionException
import io.lettuce.core.RedisCommandTimeoutException
import io.lettuce.core.RedisURI
import io.lettuce.core.codec.ByteArrayCodec
import io.lettuce.core.output.StatusOutput
import io.lettuce.core.protocol.CommandType
import org.apache.arrow.vector.types.pojo.Schema
import org.tatrman.testkit.containers.withMemoryLimit
import org.tatrman.transfer.v1.RedisEntry
import org.testcontainers.containers.GenericContainer
import org.testcontainers.utility.DockerImageName
import java.time.Duration
import kotlin.time.Duration.Companion.seconds

private const val MIB = 1024 * 1024

/** The one step that sets a value and its fingerprint, on a real Redis. */
class RedisWriteSpec :
    StringSpec({
        val container =
            GenericContainer(DockerImageName.parse("redis:7-alpine")).withExposedPorts(6379).withMemoryLimit()
        lateinit var client: RedisClient
        lateinit var ops: LettuceRedisOps
        lateinit var admin: LettuceRedisOps

        fun redis(vararg command: String) = container.execInContainer("redis-cli", *command).stdout.trim()

        beforeSpec {
            container.start()
            client = RedisClient.create("redis://${container.host}:${container.firstMappedPort}")
            ops = LettuceRedisOps(client.connect(ByteArrayCodec.INSTANCE))
            admin = LettuceRedisOps(client.connect(ByteArrayCodec.INSTANCE))
        }
        beforeTest { redis("FLUSHALL") }
        afterSpec {
            client.shutdown()
            container.stop()
        }

        fun memory(name: String): Long =
            redis("INFO", "memory")
                .lines()
                .first { it.startsWith("$name:") }
                .substringAfter(':')
                .trim()
                .toLong()

        fun bytes(text: String): ByteArray = text.toByteArray()

        fun asMover(): LettuceRedisOps {
            val uri = RedisURI.create("redis://mover:test@${container.host}:${container.firstMappedPort}")
            return LettuceRedisOps(client.connect(ByteArrayCodec.INSTANCE, uri))
        }

        fun set(
            value: ByteArray,
            fingerprint: String,
            ttlSeconds: Long?,
        ) = ops.setBoth(bytes("k"), value, bytes("k:schema-fp"), bytes(fingerprint), ttlSeconds)

        "both keys are set, with the same time to live, and replace the older ones" {
            set(bytes("old"), "fp-old", null)
            set(byteArrayOf(0, -1, 13, 10), "fp-new", 60)
            admin.get(bytes("k")) shouldBe byteArrayOf(0, -1, 13, 10)
            admin.get(bytes("k:schema-fp")) shouldBe bytes("fp-new")
            admin.pttl(bytes("k")).shouldBeInRange(50_000L..60_000L)
            admin.pttl(bytes("k:schema-fp")).shouldBeInRange(50_000L..60_000L)
        }

        "a write that is given up in the moment of its sending changes nothing, and is answered" {
            set(bytes("old"), "fp-old", null)
            val write =
                LentWrite(bytes(LettuceRedisOps.SET_BOTH), listOf(bytes("k"), bytes("f")), List(3) { bytes("new") })
            write.takeBack()
            val line = client.connect(ByteArrayCodec.INSTANCE)
            line.sync().dispatch(CommandType.EVAL, StatusOutput(ByteArrayCodec.INSTANCE), write) shouldBe "given up"
            line.sync().get(bytes("k")) shouldBe bytes("old")
            line.sync().get(bytes("f")) shouldBe null
        }

        "without a time to live the keys stay, also when the older ones had one" {
            set(bytes("old"), "fp-old", 60)
            set(bytes("new"), "fp-new", null)
            admin.pttl(bytes("k")) shouldBe -1L
            admin.pttl(bytes("k:schema-fp")) shouldBe -1L
        }

        "a write that Redis refuses leaves the older value and its fingerprint" {
            set(bytes("old"), "fp-old", null)
            redis("CONFIG", "SET", "maxmemory", "1")
            try {
                shouldThrow<RedisCommandExecutionException> { set(bytes("new"), "fp-new", 60) }
            } finally {
                redis("CONFIG", "SET", "maxmemory", "0")
            }
            admin.get(bytes("k")) shouldBe bytes("old")
            admin.get(bytes("k:schema-fp")) shouldBe bytes("fp-old")
        }

        "a large write that Redis refuses leaves none of its memory behind, and others can write" {
            set(bytes("old"), "fp-old", null)
            redis("SCRIPT", "FLUSH")
            val room = 8L * MIB
            redis("CONFIG", "SET", "maxmemory", "${memory("used_memory") + room}")
            try {
                repeat(2) {
                    shouldThrow<RedisCommandExecutionException> {
                        set(ByteArray(16 * MIB), "fp-new", 60)
                    }.message shouldContain "OOM"
                }
                memory("used_memory_vm_eval") shouldBeLessThan 1L * MIB
                // The buffer of the large command counts until a timer of Redis has taken it back. A copy in the
                // script engine would stay: only later scripts clear it, and none runs here.
                eventually(5.seconds) { redis("SET", "neighbour", "small") shouldBe "OK" }
            } finally {
                redis("CONFIG", "SET", "maxmemory", "0")
            }
            admin.get(bytes("k")) shouldBe bytes("old")
            admin.get(bytes("k:schema-fp")) shouldBe bytes("fp-old")
        }

        for (ttl in listOf(null, 60L)) {
            "a large value that was stored leaves no copy in the script engine, time to live $ttl" {
                redis("SCRIPT", "FLUSH")
                repeat(2) { set(ByteArray(64 * MIB), "fp", ttl) }
                memory("used_memory_vm_eval") shouldBeLessThan 1L * MIB
                admin.strlen(bytes("k")) shouldBe 64L * MIB
            }
        }

        "a large value can be written over itself again and again under a memory limit" {
            redis("SCRIPT", "FLUSH")
            redis("CONFIG", "SET", "maxmemory", "256mb")
            try {
                repeat(5) {
                    set(ByteArray(64 * MIB), "fp-$it", 60)
                    // The value itself takes 81 MiB. The rest is the command's buffer, which goes by a timer of Redis.
                    eventually(5.seconds) { memory("used_memory") shouldBeLessThan 90L * MIB }
                }
            } finally {
                redis("CONFIG", "SET", "maxmemory", "0")
            }
            admin.get(bytes("k:schema-fp")) shouldBe bytes("fp-4")
        }

        for ((name, clearing) in listOf("is missing" to "noSuchFunction()", "fails" to "error('no')")) {
            "the value is stored and the move succeeds when the function that clears the copy $name" {
                val script = LettuceRedisOps.SET_BOTH.replace("collectgarbage()", clearing)
                script shouldContain clearing
                set(bytes("old"), "fp-old", null)
                val endpoint = RedisEndpoint(LettuceRedisOps(client.connect(ByteArrayCodec.INSTANCE), script))
                endpoint.setLocation(RedisEntry.newBuilder().setKey("k").build())
                endpoint.commit(endpoint.begin(Schema(emptyList())))
                admin.get(bytes("k")) shouldNotBe bytes("old")
                admin.get(bytes("k:schema-fp")) shouldNotBe bytes("fp-old")
            }
        }

        "a user without the right to run EVAL gets a refusal, and the older value stays" {
            set(bytes("old"), "fp-old", null)
            redis("ACL", "SETUSER", "mover", "reset", "on", ">test", "~*", "+@all", "-eval")
            shouldThrow<RedisCommandExecutionException> {
                asMover().setBoth(bytes("k"), bytes("new"), bytes("k:schema-fp"), bytes("fp-new"), 60)
            }.message shouldContain "NOPERM"
            admin.get(bytes("k")) shouldBe bytes("old")
        }

        "a user with the commands that the reference page names can do all that charon does" {
            val commands = listOf("eval", "set", "mset", "get", "del", "exists", "strlen", "pttl")
            redis("ACL", "SETUSER", "mover", "reset", "on", ">test", "~*", *commands.map { "+$it" }.toTypedArray())
            val mover = asMover()
            for (ttl in listOf(null, 60L)) {
                mover.setBoth(bytes("k"), bytes("new"), bytes("k:schema-fp"), bytes("fp-new"), ttl)
                mover.get(bytes("k")) shouldBe bytes("new")
                mover.strlen(bytes("k")) shouldBe 3L
                mover.pttl(bytes("k"))
                mover.exists(bytes("k")) shouldBe 1L
                mover.del(bytes("k"), bytes("k:schema-fp")) shouldBe 2L
            }
        }

        "a write that gets no answer can still arrive, so nobody may call it not started" {
            // Only this case waits for the time limit. On a loaded machine a large value can take longer than that.
            val hasty =
                LettuceRedisOps(client.connect(ByteArrayCodec.INSTANCE).also { it.timeout = Duration.ofSeconds(1) })
            val docker = container.dockerClient
            docker.pauseContainerCmd(container.containerId).exec()
            try {
                shouldThrow<RedisCommandTimeoutException> {
                    hasty.setBoth(bytes("k"), bytes("late"), bytes("k:schema-fp"), bytes("fp-late"), null)
                }
            } finally {
                docker.unpauseContainerCmd(container.containerId).exec()
            }
            // The answer to this question comes after the late write, on the same connection.
            hasty.exists(bytes("k"), bytes("k:schema-fp")) shouldBe 2L
            admin.get(bytes("k")) shouldBe bytes("late")
        }
    })
