// SPDX-License-Identifier: Apache-2.0
package org.tatrman.query.grpc

import com.auth0.jwt.JWT
import com.auth0.jwt.algorithms.Algorithm
import com.sun.net.httpserver.HttpServer
import com.typesafe.config.ConfigFactory
import io.grpc.ManagedChannelBuilder
import io.grpc.Metadata
import io.grpc.netty.shaded.io.grpc.netty.NettyServerBuilder
import io.grpc.stub.MetadataUtils
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import org.tatrman.common.v1.Severity
import org.tatrman.dispatch.v1.DispatchRequest
import org.tatrman.mcp.identity.JwksBearerVerifier
import org.tatrman.plan.v1.JoinNode
import org.tatrman.plan.v1.PipelineContext
import org.tatrman.plan.v1.PlanNode
import org.tatrman.plan.v1.QualifiedName
import org.tatrman.plan.v1.SchemaCode
import org.tatrman.plan.v1.TableScanNode
import org.tatrman.query.cache.CompiledPlanCache
import org.tatrman.query.client.DispatcherClient
import org.tatrman.query.client.TranslatorClient
import org.tatrman.query.client.TranslatorDetectClient
import org.tatrman.query.client.TranslatorTranslateClient
import org.tatrman.query.client.ValidatorClient
import org.tatrman.query.retry.RetryPolicy
import org.tatrman.query.v1.QueryServiceGrpcKt
import org.tatrman.query.v1.RunRequest
import org.tatrman.query.world.Worlds
import org.tatrman.translate.v1.DetectSchemaResponse
import org.tatrman.translate.v1.Language
import org.tatrman.translate.v1.ParseResponse
import org.tatrman.translate.v1.SchemaDecision
import org.tatrman.validate.v1.ValidateResponse
import org.tatrman.worker.v1.ResultBatch
import java.net.InetSocketAddress
import java.security.KeyPairGenerator
import java.security.interfaces.RSAPrivateKey
import java.security.interfaces.RSAPublicKey
import java.time.Duration
import java.time.Instant
import java.util.Base64
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

class ScopedReadAccessSpec :
    StringSpec({
        "a signed reader reaches the protected connection with the verified opaque subject and roles" {
            ScopedReadRig().use { rig ->
                rig.run().errors() shouldBe emptyList()
                rig.dispatches.single().connectionId shouldBe RESTRICTED_CONNECTION
                rig.dispatches
                    .single()
                    .context.userId shouldBe READER
                rig.dispatches
                    .single()
                    .context.authRolesList shouldBe listOf(READER_ROLE)
                // The same parsed plan can come from cache; the caller must authorize again.
                rig.run(bearer = null).errors() shouldBe listOf("access_denied")
                rig.dispatches.size shouldBe 1
            }
        }

        "a protected read rejects missing or wrong routing and asserted or mismatched identities" {
            ScopedReadRig().use { rig ->
                rig.run(world = WEST).errors() shouldBe listOf("access_denied")
                rig.run(world = "").errors() shouldBe listOf("access_denied")
                rig.run(bearer = null).errors() shouldBe listOf("access_denied")
                rig.run(bearer = token(roles = listOf("unrelated-role"))).errors() shouldBe listOf("access_denied")
                rig.run(bearer = token(subject = "other-subject")).errors() shouldBe listOf("access_denied")
                rig.run(bearer = token(audience = "different-audience")).errors() shouldBe listOf("access_denied")
                rig.run(bearer = token(algorithm = untrustedSigner)).errors() shouldBe listOf("access_denied")
                rig.run(userId = "reader-display").errors() shouldBe listOf("access_denied")
                rig.dispatches shouldBe emptyList()
            }
        }

        "qualified ordinary namesakes keep explicit routing and an omitted unrelated read keeps default routing" {
            ScopedReadRig().use { rig ->
                rig.run(source = PUBLIC_READ, bearer = null).errors() shouldBe emptyList()
                rig.dispatches.single().connectionId shouldBe ORDINARY_CONNECTION
                rig.run(source = PUBLIC_READ, world = "", bearer = null).errors() shouldBe listOf("access_denied")
                rig.run(source = PUBLIC_READ, world = WEST, bearer = null).errors() shouldBe emptyList()
                rig.dispatches.last().connectionId shouldBe WEST_CONNECTION
                rig.run(source = UNRELATED_READ, world = "", bearer = null).errors() shouldBe emptyList()
                rig.dispatches.last().connectionId shouldBe ""
            }
        }

        "the protected path rejects the base relation, unresolved name and joins to outside relations" {
            ScopedReadRig().use { rig ->
                rig.run(source = BASE_READ, world = WEST).errors() shouldBe listOf("access_denied")
                rig.run(source = BARE_READ).errors() shouldBe listOf("access_denied")
                rig.run(source = JOIN_READ).errors() shouldBe listOf("access_denied")
                rig.dispatches shouldBe emptyList()
            }
        }

        "the final validated plan cannot change which route was authorized" {
            for (postValidate in listOf(PUBLIC_READ, UNRELATED_READ, JOIN_READ)) {
                ScopedReadRig(validatedPlan = plans.getValue(postValidate)).use { rig ->
                    rig.run().errors() shouldBe listOf("access_denied")
                    rig.dispatches shouldBe emptyList()
                }
            }
            ScopedReadRig(validatedPlan = plans.getValue(PROTECTED_READ)).use { rig ->
                rig.run(source = UNRELATED_READ).errors() shouldBe listOf("access_denied")
                rig.dispatches shouldBe emptyList()
            }
        }

        "an ordinary world mapping cannot route an unrelated query to the dedicated reader" {
            ScopedReadRig(ordinaryConnection = RESTRICTED_CONNECTION).use { rig ->
                rig.run(source = UNRELATED_READ).errors() shouldBe listOf("access_denied")
                rig.dispatches shouldBe emptyList()
            }
        }

        "the signed protected Run expires a known key during outage and refuses a retired key after recovery" {
            val clock = AtomicLong()
            val active = """{"keys":[${queryJwk()}]}"""
            val response = AtomicReference(200 to active)
            val jwks =
                HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
                    createContext("/jwks") { exchange ->
                        val (status, body) = response.get()
                        val bytes = body.toByteArray()
                        exchange.sendResponseHeaders(status, bytes.size.toLong())
                        exchange.responseBody.use { it.write(bytes) }
                    }
                    start()
                }
            try {
                val config =
                    ConfigFactory.parseString(
                        """
                        query.scoped-read {
                            relation = "reporting.documents"
                            forbidden-relation = "storage.documents"
                            world = "$RESTRICTED_WORLD"
                            connection = "$RESTRICTED_CONNECTION"
                            reader-subject = "$READER"
                            reader-role = "$READER_ROLE"
                            issuer = "$ISSUER"
                            audience = "$AUDIENCE"
                            jwks-uri = "http://127.0.0.1:${jwks.address.port}/jwks"
                        }
                        """.trimIndent(),
                    )
                val access = checkNotNull(ScopedReadAccess.fromConfig(config, clock::get))
                ScopedReadRig(protectedIngress = true, scopedReadAccess = access).use { rig ->
                    val signed = token()
                    rig.run(bearer = signed).errors() shouldBe emptyList()
                    val initialValidations = rig.validations

                    response.set(503 to "{}")
                    clock.set(Duration.ofMinutes(1).toNanos())
                    rig.run(bearer = signed).errors() shouldBe listOf("access_denied")
                    rig.dispatches.size shouldBe 1
                    rig.validations shouldBe initialValidations

                    response.set(200 to active)
                    clock.addAndGet(Duration.ofSeconds(30).toNanos())
                    rig.run(bearer = signed).errors() shouldBe emptyList()
                    rig.dispatches.size shouldBe 2
                    val recoveredValidations = rig.validations

                    response.set(200 to """{"keys":[]}""")
                    clock.addAndGet(Duration.ofMinutes(1).toNanos())
                    rig.run(bearer = signed).errors() shouldBe listOf("access_denied")
                    rig.dispatches.size shouldBe 2
                    rig.validations shouldBe recoveredValidations
                }
            } finally {
                jwks.stop(0)
            }
        }

        "protected ingress refuses ordinary plans before validation or dispatch" {
            ScopedReadRig(protectedIngress = true).use { rig ->
                rig.run(source = UNRELATED_READ).errors() shouldBe listOf("access_denied")
                rig.run(source = PUBLIC_READ, world = WEST, bearer = null).errors() shouldBe listOf("access_denied")
                rig.validations shouldBe 0
                rig.dispatches shouldBe emptyList()
                rig.run().errors() shouldBe emptyList()
                rig.dispatches.single().connectionId shouldBe RESTRICTED_CONNECTION
            }
        }
    })

private class ScopedReadRig(
    validatedPlan: PlanNode? = null,
    ordinaryConnection: String = ORDINARY_CONNECTION,
    protectedIngress: Boolean = false,
    scopedReadAccess: ScopedReadAccess? = null,
) : AutoCloseable {
    val dispatches = mutableListOf<DispatchRequest>()
    var validations = 0
        private set

    private val service =
        QueryServiceImpl(
            rawTranslator =
                TranslatorClient { request ->
                    ParseResponse
                        .newBuilder()
                        .setPlan(plans.getValue(request.source))
                        .setContext(request.context)
                        .build()
                },
            rawTranslatorDetect =
                TranslatorDetectClient {
                    DetectSchemaResponse
                        .newBuilder()
                        .setDecision(
                            SchemaDecision.CONFIRMED,
                        ).setEffectiveSchema(SchemaCode.DB)
                        .build()
                },
            rawTranslatorTranslate = TranslatorTranslateClient { error("Test requests take the DB path") },
            rawValidator =
                ValidatorClient { request ->
                    validations++
                    ValidateResponse
                        .newBuilder()
                        .setPlan(validatedPlan ?: request.plan)
                        .setContext(request.context)
                        .build()
                },
            rawDispatcher =
                DispatcherClient { request ->
                    dispatches.add(request)
                    flowOf(
                        ResultBatch
                            .newBuilder()
                            .setIsFirst(true)
                            .setIsLast(true)
                            .build(),
                    )
                },
            cache = CompiledPlanCache(maxEntries = 100, expireAfterWrite = Duration.ofMinutes(1)),
            retry = RetryPolicy(maxAttempts = 1),
            worlds = Worlds(mapOf(RESTRICTED_WORLD to ordinaryConnection, WEST to WEST_CONNECTION)),
            protectedIngress = protectedIngress,
            scopedReadAccess =
                scopedReadAccess ?: ScopedReadAccess(
                    world = RESTRICTED_WORLD,
                    connection = RESTRICTED_CONNECTION,
                    relation = "reporting.documents",
                    forbiddenRelation = "storage.documents",
                    readerSubject = READER,
                    readerRole = READER_ROLE,
                    verifier =
                        JwksBearerVerifier(
                            { kid -> keys.public.takeIf { kid == KEY_ID } as? RSAPublicKey },
                            ISSUER,
                            AUDIENCE,
                        ),
                ),
        )

    private val server =
        NettyServerBuilder
            .forAddress(InetSocketAddress("127.0.0.1", 0))
            .intercept(QueryBearer)
            .addService(service)
            .build()
            .start()

    private val channel = ManagedChannelBuilder.forAddress("127.0.0.1", server.port).usePlaintext().build()

    suspend fun run(
        source: String = PROTECTED_READ,
        world: String = RESTRICTED_WORLD,
        bearer: String? = token(),
        userId: String = READER,
    ): List<ResultBatch> {
        val headers = Metadata()
        if (bearer != null) headers.put(authorization, "Bearer $bearer")
        val request =
            RunRequest
                .newBuilder()
                .setSource(source)
                .setSourceLanguage(Language.SQL)
                .setSourceSchema(SchemaCode.DB)
                .setWorld(world)
                .setContext(
                    PipelineContext
                        .newBuilder()
                        .setUserId(
                            userId,
                        ).addAllAuthRoles(listOf(READER_ROLE, "asserted-role")),
                ).build()
        return QueryServiceGrpcKt
            .QueryServiceCoroutineStub(channel)
            .withInterceptors(MetadataUtils.newAttachHeadersInterceptor(headers))
            .withDeadlineAfter(10, TimeUnit.SECONDS)
            .run(request)
            .toList()
    }

    override fun close() {
        channel.shutdownNow()
        server.shutdownNow()
        channel.awaitTermination(5, TimeUnit.SECONDS)
        server.awaitTermination(5, TimeUnit.SECONDS)
    }
}

private fun List<ResultBatch>.errors(): List<String> =
    flatMap { it.messagesList }.filter { it.severity == Severity.ERROR }.map { it.code }

private const val RESTRICTED_WORLD = "archive"
private const val RESTRICTED_CONNECTION = "archive-read"
private const val ORDINARY_CONNECTION = "archive-ordinary"
private const val WEST = "west"
private const val WEST_CONNECTION = "west-read"
private const val READER = "reader-subject-17"
private const val READER_ROLE = "document-reader"
private const val ISSUER = "urn:query:test-issuer"
private const val AUDIENCE = "query-test"
private const val KEY_ID = "test-key"
private const val PROTECTED_READ = "SELECT id FROM reporting.documents"
private const val PUBLIC_READ = "SELECT id FROM public.documents"
private const val BARE_READ = "SELECT id FROM documents"
private const val BASE_READ = "SELECT id FROM storage.documents"
private const val UNRELATED_READ = "SELECT id FROM public.labels"
private const val JOIN_READ = "SELECT d.id FROM reporting.documents d JOIN public.labels l ON d.id = l.id"
private val authorization = Metadata.Key.of("authorization", Metadata.ASCII_STRING_MARSHALLER)

private fun scan(
    namespace: String,
    table: String,
): PlanNode =
    PlanNode
        .newBuilder()
        .setTableScan(
            TableScanNode.newBuilder().setTable(
                QualifiedName
                    .newBuilder()
                    .setSchemaCode(SchemaCode.DB)
                    .setNamespace(namespace)
                    .setName(table),
            ),
        ).build()

private val plans =
    mapOf(
        PROTECTED_READ to scan("reporting", "documents"),
        PUBLIC_READ to scan("public", "documents"),
        BARE_READ to scan("", "documents"),
        BASE_READ to scan("storage", "documents"),
        UNRELATED_READ to scan("public", "labels"),
        JOIN_READ to
            PlanNode
                .newBuilder()
                .setJoin(
                    JoinNode.newBuilder().setLeft(scan("reporting", "documents")).setRight(scan("public", "labels")),
                ).build(),
    )

private val keys = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
private val signer = Algorithm.RSA256(keys.public as RSAPublicKey, keys.private as RSAPrivateKey)
private val untrustedSigner =
    KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair().let {
        Algorithm.RSA256(it.public as RSAPublicKey, it.private as RSAPrivateKey)
    }

private fun queryJwk(): String {
    val pub = keys.public as RSAPublicKey
    val encoder = Base64.getUrlEncoder().withoutPadding()
    val modulus = encoder.encodeToString(pub.modulus.toByteArray())
    val exponent = encoder.encodeToString(pub.publicExponent.toByteArray())
    return """{"kty":"RSA","kid":"$KEY_ID","n":"$modulus","e":"$exponent"}"""
}

private fun token(
    subject: String = READER,
    roles: List<String> = listOf(READER_ROLE),
    audience: String = AUDIENCE,
    algorithm: Algorithm = signer,
): String =
    JWT
        .create()
        .withKeyId(KEY_ID)
        .withIssuer(ISSUER)
        .withAudience(audience)
        .withSubject(subject)
        .withClaim("preferred_username", "reader-display")
        .withClaim("realm_access", mapOf("roles" to roles))
        .withExpiresAt(Instant.now().plusSeconds(120))
        .sign(algorithm)
