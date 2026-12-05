package net.sculknet.sculklink.transport;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;

final class SdpLimiter {
    private static final String CANDIDATE = "a=candidate:";

    private SdpLimiter() {
    }

    static String limit(String sdp, int maxChars) {
        if (sdp.length() <= maxChars) {
            return sdp;
        }
        List<String> lines = new ArrayList<>(Arrays.asList(sdp.split("(?<=\n)")));
        List<String> candidates = new ArrayList<>();
        for (String line : lines) {
            if (line.startsWith(CANDIDATE)) {
                candidates.add(line);
            }
        }
        candidates.sort(Comparator.comparingInt(SdpLimiter::rank).thenComparingLong(SdpLimiter::priority));
        int length = sdp.length();
        for (String candidate : candidates) {
            if (length <= maxChars) {
                break;
            }
            lines.remove(candidate);
            length -= candidate.length();
        }
        return String.join("", lines);
    }

    // Candidate line: foundation component transport priority address port "typ" type ...
    private static int rank(String line) {
        String[] parts = line.trim().split(" ");
        if (parts.length < 8) {
            return 0;
        }
        if (parts[2].equalsIgnoreCase("tcp")) {
            return 0;
        }
        return switch (parts[7]) {
            case "host" -> 1;
            case "relay" -> 3;
            default -> 2;
        };
    }

    private static long priority(String line) {
        String[] parts = line.trim().split(" ");
        try {
            return parts.length > 3 ? Long.parseLong(parts[3]) : 0;
        } catch (NumberFormatException e) {
            return 0;
        }
    }
}
