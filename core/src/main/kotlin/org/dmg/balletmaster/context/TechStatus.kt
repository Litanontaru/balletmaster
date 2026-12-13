package org.dmg.balletmaster.context

import org.dmg.balletmaster.store.Value

enum class TechStatus : Value {
    SKIP,
    BLOCKED,
    STALE,
    NO_CALL
}
