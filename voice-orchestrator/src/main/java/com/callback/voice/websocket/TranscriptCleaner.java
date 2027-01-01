package com.callback.voice.websocket;

import java.util.regex.Pattern;

/**
 * Removes the tags Whisper writes for non-speech sound, such as [BLANK_AUDIO], [ Silence ] or
 * (upbeat music), wherever they appear in a transcript.
 */
final class TranscriptCleaner {

    // A tag stands on its own and holds words: "O(n)", "arr[i]" and "(1)" are speech.
    private static final Pattern TAG = Pattern.compile(
            "(?<![\\p{L}\\p{N}_])(?:\\[(?=[^\\[\\]]*\\p{L}[^\\[\\]]*\\p{L})[^\\[\\]]*]"
                    + "|\\((?=[^()]*\\p{L}[^()]*\\p{L})[^()]*\\))"
                    // All-caps tags are stripped even when stuck to the word before them.
                    + "|\\[[A-Z][A-Z_ ]+]");
    private static final Pattern WHITESPACE = Pattern.compile("\\s+");
    private static final Pattern WORD_CHARACTER = Pattern.compile("[\\p{L}\\p{N}]");

    private TranscriptCleaner() {
    }

    /** The spoken words, single-spaced; empty when no words are left. */
    static String clean(String transcript) {
        String spoken = WHITESPACE.matcher(TAG.matcher(transcript).replaceAll(" ")).replaceAll(" ").trim();
        return WORD_CHARACTER.matcher(spoken).find() ? spoken : "";
    }
}
