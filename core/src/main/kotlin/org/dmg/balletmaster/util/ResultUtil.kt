package org.dmg.balletmaster.util

import org.dmg.balletmaster.Try

operator fun <T, R> Result<T>.plus(action: (T) -> Result<R>): Result<R> =
    fold(action, Result.Companion::failure)

infix fun <T, R> Result<T>.and(action: (T) -> Try<R>): Try<R> =
    fold(action, Try.Companion::error)

infix fun <T, R> Result<T>.and(value: Try<R>): Try<R> =
    fold({ value }, Try.Companion::error)
