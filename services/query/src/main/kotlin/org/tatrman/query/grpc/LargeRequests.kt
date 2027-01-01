// SPDX-License-Identifier: Apache-2.0
package org.tatrman.query.grpc

import com.google.protobuf.ByteString
import com.google.protobuf.CodedInputStream
import com.google.protobuf.UnknownFieldSet
import com.google.protobuf.WireFormat
import io.grpc.Context
import io.grpc.KnownLength
import io.grpc.Metadata
import io.grpc.MethodDescriptor.Marshaller
import io.grpc.MethodDescriptor.PrototypeMarshaller
import io.grpc.ServerBuilder
import io.grpc.ServerMethodDefinition
import io.grpc.ServerServiceDefinition
import io.grpc.ServerStreamTracer
import io.grpc.ServiceDescriptor
import io.grpc.Status
import org.slf4j.LoggerFactory
import org.tatrman.query.v1.RunRequest
import java.io.InputStream

/**
 * How many large requests are in the heap at the same time. Each one takes [room] for all that it needs there, from
 * its message to its last answer, and one that finds none is refused before it is read: until then its bytes are
 * outside the heap. One that needs more than the whole [room] is taken when no other is there.
 *
 * It belongs to a server twice, and [serve] is the way to both: as the factory of its stream tracers, which gives each
 * call its own [Call] and says when the call is over, and around the service.
 */
internal class LargeRequests(
    /** In bytes of the heap. */
    private val room: Long,
) : ServerStreamTracer.Factory() {
    private var taken = 0L

    /** What all requests that are in the heap now have taken. */
    val inUse: Long
        get() = synchronized(this) { taken }

    override fun newServerStreamTracer(
        fullMethodName: String,
        headers: Metadata,
    ): ServerStreamTracer = Call()

    /** Puts [service] on [server], with each [RunRequest] asking for its room before it is read. */
    fun <T : ServerBuilder<T>> serve(
        server: T,
        service: ServerServiceDefinition,
    ): T = server.addStreamTracerFactory(this).addService(asking(service))

    private fun asking(service: ServerServiceDefinition): ServerServiceDefinition {
        val methods = service.methods.map { asking(it) }
        val descriptor =
            ServiceDescriptor
                .newBuilder(service.serviceDescriptor.name)
                .setSchemaDescriptor(service.serviceDescriptor.schemaDescriptor)
                .apply { methods.forEach { addMethod(it.methodDescriptor) } }
                .build()
        return ServerServiceDefinition.builder(descriptor).apply { methods.forEach { addMethod(it) } }.build()
    }

    private fun <Q : Any, A : Any> asking(method: ServerMethodDefinition<Q, A>): ServerMethodDefinition<Q, A> {
        val descriptor = method.methodDescriptor
        val reader = descriptor.requestMarshaller
        if ((reader as? PrototypeMarshaller<Q>)?.messagePrototype !is RunRequest) return method
        @Suppress("UNCHECKED_CAST")
        val asking = Asking(reader as Marshaller<RunRequest>) as Marshaller<Q>
        return ServerMethodDefinition.create(
            descriptor.toBuilder(asking, descriptor.responseMarshaller).build(),
            method.serverCallHandler,
        )
    }

    private class Asking(
        private val reader: Marshaller<RunRequest>,
    ) : Marshaller<RunRequest> by reader {
        override fun parse(stream: InputStream): RunRequest {
            // A compressed message does not say its length, and nobody sends one here.
            val size = if (stream is KnownLength) stream.available() else 0
            val call = CALL.get()
            return if (call == null || call.takes(size)) reader.parse(stream) else head(stream)
        }
    }

    /** One call to the server, and what it has taken. */
    internal inner class Call : ServerStreamTracer() {
        private var own = 0L
        private var runs = false
        private var over = false

        /** Its request was not read: only its [head] is there. */
        @Volatile
        var refused = false
            private set

        override fun filterContext(context: Context): Context = context.withValue(CALL, this)

        /** Whether a message of [size] bytes may be read. */
        fun takes(size: Int): Boolean {
            if (size < LARGE) return true
            val need = size.toLong() * TIMES_IN_HEAP
            return synchronized(this@LargeRequests) {
                // A call that is over would never give anything back.
                refused = over || taken > 0 && taken + need > room
                if (!refused) {
                    own += need
                    taken += need
                } else if (!over) {
                    log.warn("No room for a request of {} bytes: {} of {} are taken in the heap", size, taken, room)
                }
                !refused
            }
        }

        fun begins() = synchronized(this@LargeRequests) { runs = true }

        fun ends() = synchronized(this@LargeRequests) { givesBack() }

        /** The caller may be gone while the work on its request still goes on: then that gives back what it took. */
        override fun streamClosed(status: Status) =
            synchronized(this@LargeRequests) {
                over = true
                if (!runs) givesBack()
            }

        private fun givesBack() {
            taken -= own
            own = 0
        }
    }

    companion object {
        private val log = LoggerFactory.getLogger(LargeRequests::class.java)
        private val CALL = Context.key<Call>("query-large-request")

        /** A smaller message asks for nothing, and is never refused. */
        const val LARGE = 256 * 1024

        /** What a request needs in the heap for each byte of its message. */
        const val TIMES_IN_HEAP = 30

        /** The largest field that [head] keeps. */
        private const val KEPT = 16 * 1024

        /** Whether the request of the present call was not read for want of room. */
        val refused: Boolean
            get() = CALL.get()?.refused == true

        /** Does [work] on the request of the present call, and gives back afterwards what that has taken. */
        suspend fun <T> during(work: suspend () -> T): T {
            val call = CALL.get() ?: return work()
            call.begins()
            try {
                return work()
            } finally {
                call.ends()
            }
        }

        /** A request without its large fields: enough to say whose it is. */
        private fun head(stream: InputStream): RunRequest {
            val from = CodedInputStream.newInstance(stream)
            from.setSizeLimit(Int.MAX_VALUE)
            val kept = UnknownFieldSet.newBuilder()
            while (true) {
                val tag = from.readTag()
                if (tag == 0) break
                if (WireFormat.getTagWireType(tag) != WireFormat.WIRETYPE_LENGTH_DELIMITED) {
                    kept.mergeFieldFrom(tag, from)
                    continue
                }
                val length = from.readRawVarint32()
                if (length > KEPT) {
                    from.skipRawBytes(length)
                } else {
                    val field = UnknownFieldSet.Field.newBuilder()
                    field.addLengthDelimited(ByteString.copyFrom(from.readRawBytes(length)))
                    kept.mergeField(WireFormat.getTagFieldNumber(tag), field.build())
                }
            }
            return RunRequest.parseFrom(kept.build().toByteString())
        }
    }
}
