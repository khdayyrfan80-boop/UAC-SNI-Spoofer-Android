// UAC Direct Core
// Copyright (c) 2026 Floxu1 (behroozuac) - UAC-authored contributions only.
// SPDX-License-Identifier: AGPL-3.0-only
// Additional terms: core/direct/NOTICE.md (repository root; AGPL-3.0 sections 7(b), 7(c)).
// Third-party rights and attributions are preserved.

package com.uacspoofer.mobile.engine

internal object EngineDirectIntro {
    const val FLAG_KEY = "direct_intro_214"

    fun resolve(stored: EngineMode, introApplied: Boolean): EngineMode =
        // Modified 2026-12: first launch opens Tor, the only engine that needs no license.
        if (introApplied) stored else EngineMode.TOR_WEBTUNNEL
}
