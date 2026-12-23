package dev.relay;

import static java.util.Locale.ROOT;

import java.util.*;
import java.util.regex.*;

final class Guard {
  // Preserve order and multiplicity: swapping source/destination amounts matters.
  private static final Pattern TRAILING = Pattern.compile("[.?!]+$");
  private static final Pattern FACT =
      Pattern.compile(
          "(?iu)\\b[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}\\b|"
              + "(?:[$€£₹¥]\\s*)?[+-]?[\\p{L}_-]*\\d[\\p{L}\\d_.:/%-]*(?:,\\d+)*|"
              + "\\b(?:plan|tier|region|project|tenant|user|account|workspace|team|customer|product|version|environment)\\s+[\\w-]+|"
              + "\\b(?:free|basic|standard|starter|premium|enterprise|plus|pro|gold|silver|trial|production|staging|sandbox|monthly|annual|yearly|usd|eur|inr|gbp|today|tomorrow|yesterday|january|february|march|april|may|june|july|august|september|october|november|december|monday|tuesday|wednesday|thursday|friday|saturday|sunday)\\b|"
              + "[\\w.+-]+@[\\w.-]+|https?://\\S+|[\"`][^\"`]+[\"`]");
  private static final Pattern POLARITY =
      Pattern.compile(
          "(?iu)\\b(?:not|no|never|without|non|cannot|can['’]t|\\w+n['’]t|except|only|unless|exclude|include|"
              + "allow|deny|enabled?|disabled?|enabling|disabling|activated?|deactivated?|added|add|deleted?|removed?|created?|increase|decrease|start|stop|open|close|grant|revoke|accept|reject|cancel|restore|import|export|upgrade|downgrade|turn"
              + " on|turn off|before|after|above|below|more|less|send|receive|lock|unlock|opt"
              + " in|opt out|public|private|on|off)\\b");
  private static final Pattern NAMED =
      Pattern.compile("\\b(?:[A-Z][a-z]+[A-Z]\\w*|[A-Z]{2,}|[A-Z][a-z]+|[A-Z])\\b");
  private static final Set<String> STARTERS =
      Set.of(
          "what", "where", "when", "why", "who", "which", "how", "is", "will", "are", "does", "do",
          "can", "could", "would", "should", "tell", "explain", "please", "give", "find", "steps",
          "show", "my", "the", "a", "an");

  private static List<String> extract(Pattern p, String q) {
    return p.matcher(q)
        .results()
        .filter(
            m -> p != NAMED || m.start() != 0 || !STARTERS.contains(m.group().toLowerCase(ROOT)))
        .map(m -> TRAILING.matcher(m.group().toLowerCase(ROOT)).replaceAll(""))
        .filter(x -> !x.equals("i"))
        .toList();
  }

  static boolean safe(String a, String b, boolean aggressive) {
    return extract(POLARITY, a).equals(extract(POLARITY, b))
        && (aggressive
            || (extract(FACT, a).equals(extract(FACT, b))
                && extract(NAMED, a).equals(extract(NAMED, b))));
  }
}
