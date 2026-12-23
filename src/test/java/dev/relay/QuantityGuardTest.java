package dev.relay;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;

class QuantityGuardTest {

    private static final String FIVE =
            "Explain Redis caching in exactly five simple bullet points.";

    private static final String REPHRASED =
            "Can you explain Redis caching in exactly five simple bullet points?";

    @Test
    void validParaphrase() {

        assertTrue(
                Guard.safe(FIVE, REPHRASED, false)
        );

        assertTrue(
                Guard.safe(REPHRASED, FIVE, true)
        );
    }

    @Test
    void differentQuantitiesMustMissEvenOnFaqRoute() {

        for (boolean aggressive : new boolean[]{false, true}) {

            for (String count : new String[]{
                    "ten",
                    "TEN",
                    "two",
                    "twenty-five",
                    "10",
                    "fifty"
            }) {

                String other = FIVE.replace("five", count);

                assertFalse(
                        Guard.safe(other, FIVE, aggressive),
                        other
                );

                assertFalse(
                        Guard.safe(FIVE, other, aggressive),
                        other
                );
            }

            assertFalse(
                    Guard.safe(
                            "List 5 examples",
                            "List 10 examples",
                            aggressive
                    )
            );

            assertFalse(
                    Guard.safe(
                            "five groups of 3",
                            "3 groups of five",
                            aggressive
                    )
            );

            assertFalse(
                    Guard.safe(
                            "ten vs twenty",
                            "twenty vs ten",
                            aggressive
                    )
            );

            assertFalse(
                    Guard.safe(
                            "ten ten",
                            "ten",
                            aggressive
                    )
            );

            assertFalse(
                    Guard.safe(
                            "the fifth item",
                            "the tenth item",
                            aggressive
                    )
            );

            assertFalse(
                    Guard.safe(
                            "one hundred",
                            "one thousand",
                            aggressive
                    )
            );
        }
    }

    @Test
    void allDistinctCountsZeroThroughTwenty() {

        String[] words = (
                "zero one two three four five six seven eight nine ten "
                + "eleven twelve thirteen fourteen fifteen sixteen "
                + "seventeen eighteen nineteen twenty"
        ).split(" ");

        for (String first : words) {

            for (String second : words) {

                String incoming =
                        FIVE.replace("five", first);

                String cached =
                        REPHRASED.replace("five", second);

                assertEquals(
                        first.equals(second),
                        Guard.safe(incoming, cached, false),
                        "Failed comparison: "
                                + first
                                + " vs "
                                + second
                );
            }
        }
    }
}