// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 Off-Grid Cyberdeck LLC (d/b/a GRIDBASE) <info@gridbase.net>

package com.atakmap.android.meshcore.companion;

/**
 * Tiny pluggable logger so the protocol core stays pure JVM (no android.util.Log).
 * The Android layer supplies an adapter; tests and CLI tools can use {@link #NONE}
 * or a capturing fake.
 */
public interface CompanionLogger {

    void debug(String msg);

    void warn(String msg);

    /** Discards everything. */
    CompanionLogger NONE = new CompanionLogger() {
        @Override
        public void debug(String msg) {
        }

        @Override
        public void warn(String msg) {
        }
    };
}
