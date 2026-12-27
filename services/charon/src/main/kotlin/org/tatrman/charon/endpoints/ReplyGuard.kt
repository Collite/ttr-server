// SPDX-License-Identifier: Apache-2.0
package org.tatrman.charon.endpoints

import io.lettuce.core.protocol.CommandHandler
import io.lettuce.core.protocol.CompleteableCommand
import io.netty.channel.Channel
import io.netty.channel.ChannelHandlerContext
import io.netty.channel.ChannelDuplexHandler
import io.netty.channel.ChannelPromise
import io.netty.util.ReferenceCountUtil
import org.slf4j.LoggerFactory

private val log = LoggerFactory.getLogger(ReplyGuard::class.java)

/**
 * Closes the line to Redis at once when an answer could not be read to its end; Lettuce then makes a new one.
 *
 * Lettuce does so for an exception, not for an error such as an OutOfMemoryError. It would go on in the middle of the
 * broken answer, and could give what is left of it to the next command, which may belong to another move.
 *
 * It also closes a line that takes nothing any more: a command has come to its time limit, and its own bytes have not all
 * gone out. They wait outside the heap, a whole value each, and only the end of the line frees them. A Redis that has
 * taken the command and is late with its answer keeps its line.
 */
internal class ReplyGuard private constructor() : ChannelDuplexHandler() {
    private var broken = false

    override fun channelRead(
        ctx: ChannelHandlerContext,
        msg: Any,
    ) {
        if (broken) {
            ReferenceCountUtil.release(msg)
            return
        }
        // Called directly: an error that a handler throws never comes back to the one before it.
        val reader = ctx.pipeline().context(CommandHandler::class.java)
        try {
            (reader.handler() as CommandHandler).channelRead(reader, msg)
        } catch (e: Throwable) {
            broken = true
            log.warn("an answer of Redis could not be read, the line is made anew: {}", e.toString())
            ctx.close()
            // Fails the command whose answer it was. The others are sent again on the new line.
            ctx.fireExceptionCaught(e)
        }
    }

    override fun write(
        ctx: ChannelHandlerContext,
        msg: Any,
        promise: ChannelPromise,
    ) {
        val sent = promise.unvoid()
        for (command in if (msg is Collection<*>) msg else listOf(msg)) {
            if (command !is CompleteableCommand<*>) continue
            command.onComplete { _, error ->
                if (error != null) ctx.executor().execute { giveUp(ctx, sent) }
            }
        }
        ctx.write(msg, sent)
    }

    private fun giveUp(
        ctx: ChannelHandlerContext,
        sent: ChannelPromise,
    ) {
        // On the line's own thread: the bytes can have gone out since.
        if (sent.isDone || !ctx.channel().isOpen) return
        log.warn("Redis has not taken a command within its time limit, the line is made anew")
        ctx.close()
    }

    companion object {
        fun addTo(channel: Channel) {
            val reader = channel.pipeline().context(CommandHandler::class.java)
            channel.pipeline().addBefore(reader.name(), "charon-reply-guard", ReplyGuard())
        }
    }
}
