package dev.relay;

import static java.util.Locale.ROOT;

import java.util.*;
import java.util.regex.*;

final class Guard {

    /*
     * Remove trailing punctuation from extracted entities.
     */
    private static final Pattern TRAILING =
            Pattern.compile("[.?!]+$");

    /*
     * Detect numerical values, dates, IDs, currencies,
     * versions, subscription plans and named resources.
     */
    private static final Pattern FACT =
            Pattern.compile(
                    "(?iu)\\b[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}\\b|"

                    + "(?:[$€£₹¥]\\s*)?[+-]?[\\p{L}_-]*\\d"
                    + "[\\p{L}\\d_.:/%-]*(?:,\\d+)*|"

                    + "\\b(?:plan|tier|region|project|tenant|user|account|"
                    + "workspace|team|customer|product|version|environment)"
                    + "\\s+[\\w-]+|"

                    + "\\b(?:free|basic|standard|starter|premium|enterprise|"
                    + "plus|pro|gold|silver|trial|production|staging|sandbox|"
                    + "monthly|annual|yearly|usd|eur|inr|gbp|today|tomorrow|"
                    + "yesterday|january|february|march|april|may|june|july|"
                    + "august|september|october|november|december|monday|"
                    + "tuesday|wednesday|thursday|friday|saturday|sunday)\\b|"

                    + "[\\w.+-]+@[\\w.-]+|https?://\\S+|"
                    + "[\"`][^\"`]+[\"`]"
            );

    /*
     * Quantity guard.
     *
     * Detect numeric digits, English number words,
     * ordinal numbers and common quantity expressions.
     *
     * Preserve order and multiplicity.
     *
     * Examples that must produce cache misses:
     *
     * five vs ten
     * 5 vs 10
     * first vs second
     * one hundred vs one thousand
     * double vs triple
     * 3 groups of five vs five groups of 3
     */
    private static final Pattern QUANTITY =
            Pattern.compile(
                    "(?iu)\\p{Nd}+(?:[.,]\\p{Nd}+)*|\\b(?:"

                    + "zero|one|two|three|four|five|six|seven|eight|nine|"
                    + "ten|eleven|twelve|thirteen|fourteen|fifteen|"
                    + "sixteen|seventeen|eighteen|nineteen|"

                    + "twenty|thirty|forty|fifty|sixty|seventy|"
                    + "eighty|ninety|"

                    + "hundred|thousand|million|billion|trillion|"
                    + "lakh|crore|"

                    + "first|second|third|fourth|fifth|sixth|seventh|"
                    + "eighth|ninth|tenth|eleventh|twelfth|thirteenth|"
                    + "fourteenth|fifteenth|sixteenth|seventeenth|"
                    + "eighteenth|nineteenth|twentieth|thirtieth|"
                    + "fortieth|fiftieth|sixtieth|seventieth|eightieth|"
                    + "ninetieth|hundredth|thousandth|"

                    + "single|double|triple|once|twice|thrice|"
                    + "dozen|pair|half|quarter"

                    + ")\\b"
            );

    /*
     * Detect negation, opposite actions and changes
     * in the logical meaning of a request.
     */
    private static final Pattern POLARITY =
            Pattern.compile(
                    "(?iu)\\b(?:"

                    + "not|no|never|without|non|cannot|can['’]t|"
                    + "\\w+n['’]t|except|only|unless|exclude|include|"

                    + "allow|deny|enabled?|disabled?|enabling|"
                    + "disabling|activated?|deactivated?|added|add|"
                    + "deleted?|removed?|created?|increase|decrease|"

                    + "start|stop|open|close|grant|revoke|accept|reject|"
                    + "cancel|restore|import|export|upgrade|downgrade|"

                    + "turn on|turn off|before|after|above|below|"
                    + "more|less|send|receive|lock|unlock|"

                    + "opt in|opt out|public|private|on|off"

                    + ")\\b"
            );

    /*
     * Detect named entities and capitalized identifiers.
     */
    private static final Pattern NAMED =
            Pattern.compile(
                    "\\b(?:[A-Z][a-z]+[A-Z]\\w*|"
                    + "[A-Z]{2,}|[A-Z][a-z]+|[A-Z])\\b"
            );

    /*
     * Common sentence starters should not automatically
     * be interpreted as named entities.
     */
    private static final Set<String> STARTERS =
            Set.of(
                    "what",
                    "where",
                    "when",
                    "why",
                    "who",
                    "which",
                    "how",
                    "is",
                    "will",
                    "are",
                    "does",
                    "do",
                    "can",
                    "could",
                    "would",
                    "should",
                    "tell",
                    "explain",
                    "please",
                    "give",
                    "find",
                    "steps",
                    "show",
                    "my",
                    "the",
                    "a",
                    "an"
            );

    /*
     * Extract matching tokens while preserving
     * their original order and frequency.
     */
    private static List<String> extract(
            Pattern pattern,
            String query
    ) {

        return pattern.matcher(query)
                .results()

                .filter(match ->
                        pattern != NAMED
                        || match.start() != 0
                        || !STARTERS.contains(
                                match.group().toLowerCase(ROOT)
                        )
                )

                .map(match ->
                        TRAILING.matcher(
                                match.group().toLowerCase(ROOT)
                        ).replaceAll("")
                )

                .filter(token -> !token.equals("i"))

                .toList();
    }

    /*
     * Determine whether a semantic cache candidate
     * is safe to reuse.
     */
    static boolean safe(
            String incoming,
            String cached,
            boolean aggressive
    ) {

        // Layer 1: Quantity validation
        if (!extract(QUANTITY, incoming)
                .equals(extract(QUANTITY, cached))) {

            return false;
        }

        // Layer 2: Negation and action validation
        if (!extract(POLARITY, incoming)
                .equals(extract(POLARITY, cached))) {

            return false;
        }

        // Aggressive mode relaxes named-entity checking.
        if (aggressive) {
            return true;
        }

        // Layer 3: Factual entity validation
        if (!extract(FACT, incoming)
                .equals(extract(FACT, cached))) {

            return false;
        }

        // Layer 4: Named-entity validation
        return extract(NAMED, incoming)
                .equals(extract(NAMED, cached));
    }
}