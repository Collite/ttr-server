// SPDX-License-Identifier: Apache-2.0
package org.tatrman.charon.endpoints

import io.lettuce.core.protocol.CommandHandler
import io.netty.channel.Channel
import io.netty.channel.ChannelHandlerContext
import io.netty.channel.ChannelInboundHandlerAdapter
import io.netty.util.ReferenceCountUtil
import org.slf4j.LoggerFactory

private val log = LoggerFactory.getLogger(ReplyGuard::class.java)

/**
 * Closes the line to Redis at once when an answer could not be read to its end; Lettuce then makes a new one.
 *
 * Lettuce does so for an exception, not for an error such as an OutOfMemoryError. It would go on in the middle of the
 * broken answer, and could give what is left of it to the next command, which may belong to another move.
 */
internal class ReplyGuard private constructor() : ChannelInboundHandlerAdapter() {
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

    companion object {
        fun addTo(channel: Channel) {
            val reader = channel.pipeline().context(CommandHandler::class.java)
            channel.pipeline().addBefore(reader.name(), "charon-reply-guard", ReplyGuard())
        }
    }
}
