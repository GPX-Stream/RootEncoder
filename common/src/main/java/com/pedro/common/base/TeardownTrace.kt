package com.pedro.common.base

/**
 * GPX R85 — what a client's teardown seam reports: the teardown asked for the client's teardown lock
 * ([WAITING]), then holds it ([ACQUIRED]). Used by tests only, so they can show one teardown waiting
 * for another by the order of these reports rather than by a sleep.
 */
enum class TeardownTrace { WAITING, ACQUIRED }
