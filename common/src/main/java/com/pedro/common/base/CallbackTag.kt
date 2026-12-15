package com.pedro.common.base

import kotlinx.coroutines.ThreadContextElement
import kotlinx.coroutines.asContextElement

/**
 * GPX R81 — a value a caller attaches to one request (a connect, a camera open) so that every
 * callback that request causes can say which request it is for, whatever thread it runs on.
 *
 * The caller wraps its call in [withTag]. The library reads [current] on the calling thread when it
 * accepts the request, and sets the same tag around each callback for that request: with [withTag]
 * for a plain callback, with [element] for a coroutine and everything it starts. A listener reads
 * [current] inside the callback. Outside a tagged request [current] is null.
 *
 * Fork plan entries: R81 ([ConnectTag]), R82 (the camera open tag).
 */
open class CallbackTag {

  private val tag = ThreadLocal<Any?>()

  /** The tag of the request the running callback answers, or null outside a tagged request. */
  fun current(): Any? = tag.get()

  /** Runs [block] with [requestTag] set, and restores the tag that was set before, even on a throw. */
  fun <T> withTag(requestTag: Any?, block: () -> T): T {
    val previous = tag.get()
    tag.set(requestTag)
    try {
      return block()
    } finally {
      tag.set(previous)
    }
  }

  /** The coroutine context element that sets [requestTag] on every thread the coroutine runs on. */
  fun element(requestTag: Any?): ThreadContextElement<Any?> = tag.asContextElement(requestTag)
}
