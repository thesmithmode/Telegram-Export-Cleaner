package com.tcleaner.bot;

import java.util.function.Supplier;

/** Registers work at the position of its Telegram update. Returns null if a later cancel covers it. */
interface BotWorkAdmission {
    BotWorkAdmission IMMEDIATE = Supplier::get;

    <T> T start(Supplier<T> register);
}
