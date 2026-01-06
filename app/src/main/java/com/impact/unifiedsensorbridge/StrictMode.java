package com.impact.unifiedsensorbridge;

/**
 * Central switch for "no-heuristics / raw-first" enforcement.
 *
 * STRICT_RAW_ONLY=true means:
 * - Always log rawBase64/len/uuid/counter
 * - Only fill decoded numeric fields when they come from a spec-defined parser
 * - Never emit placeholder values that could look like real measurements
 */
final class StrictMode {
    private StrictMode() {}

    /**
     * When true, disable all non-spec decoders and all guessed/legacy mappings.
     */
    static final boolean STRICT_RAW_ONLY = true;
}
