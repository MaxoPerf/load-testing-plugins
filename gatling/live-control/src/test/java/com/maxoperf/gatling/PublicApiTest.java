package com.maxoperf.gatling;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.lang.reflect.Member;
import java.lang.reflect.Modifier;
import java.util.Arrays;
import java.util.List;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

/** User scripts compile against these signatures; changing one breaks them. */
class PublicApiTest {

  @Test
  void signaturesUnchanged() {
    List<String> expected =
        Stream.of(
                "public static final int VUS_UNBOUNDED",
                "public static int vus()",
                "public static double throughputRps()",
                "public static java.time.Duration pace()",
                "public static long paceMillis()",
                "public static java.util.Optional<java.lang.String> property(java.lang.String)",
                "public static java.lang.String property(java.lang.String,java.lang.String)",
                "public static boolean paused()",
                "public static boolean admitted(long)",
                "public static boolean admitted()",
                "public static long revision()",
                "public static java.lang.String describe()")
            .sorted()
            .collect(Collectors.toList());

    List<String> actual =
        Stream.concat(
                Arrays.stream(MaxoPerf.class.getDeclaredFields())
                    .filter(PublicApiTest::isPublic)
                    .map(f -> f.toGenericString().replace("com.maxoperf.gatling.MaxoPerf.", "")),
                Arrays.stream(MaxoPerf.class.getDeclaredMethods())
                    .filter(PublicApiTest::isPublic)
                    .map(m -> m.toGenericString().replace("com.maxoperf.gatling.MaxoPerf.", "")))
            .sorted()
            .collect(Collectors.toList());

    assertEquals(expected, actual);
    assertEquals(Modifier.PUBLIC | Modifier.FINAL, MaxoPerf.class.getModifiers());
    assertEquals(0, MaxoPerf.class.getConstructors().length);
    assertEquals(Integer.MAX_VALUE, MaxoPerf.VUS_UNBOUNDED);
  }

  private static boolean isPublic(Member member) {
    return Modifier.isPublic(member.getModifiers());
  }
}
