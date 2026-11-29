package org.project.domain.tag.util;

import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ThreadLocalRandom;

public final class TagColorPalette {

    private static final List<String> COLORS = List.of(
            "rose", "orange", "amber", "lime", "green",
            "teal", "cyan", "sky", "violet", "magenta"
    );

    private static final Map<String, String> LEGACY_COLORS = Map.of(
            "red", "rose", "yellow", "amber", "purple", "violet",
            "light-blue", "sky", "blue", "teal", "pink", "lime"
    );

    public static String normalize(String storedColor) {
        return LEGACY_COLORS.getOrDefault(storedColor, storedColor);
    }

    private TagColorPalette() {
    }

    public static String randomColor() {
        return COLORS.get(ThreadLocalRandom.current().nextInt(COLORS.size()));
    }

    public static String firstAvailableColor(Collection<String> usedColors) {
        return COLORS.stream()
                .filter(color -> !usedColors.contains(color))
                .findFirst()
                .orElseThrow(() -> new IllegalStateException("사용 가능한 태그 색상이 없습니다."));
    }

    public static List<String> colors() {
        return COLORS;
    }
}
