package org.project.domain.review.support;

import java.util.Optional;
import java.util.regex.Pattern;

// 반영 문장을 본문에 넣고 뺀다. 메모 본문 형식(줄바꿈 텍스트)은 그대로 둔다.
// - 다듬은 문장: 첫 줄이 짚은 문장을 대신하고, 나머지 줄은 그 줄 바로 아래에 들어간다(replaceAnchor ↔ restoreAnchor)
// - 원문 그대로: 짚은 문장은 두고 그 줄 바로 아래에 새 줄로 들어간다(insertAfterAnchorLine ↔ removeAfterAnchorLine)
public final class AppliedTextInserter {

    // 목록 기호만 있거나, 앞 문장이 끝난 바로 뒤
    private static final Pattern SENTENCE_START = Pattern.compile("\\s*(?:(?:[-*>•]|\\d+[.)])\\s+)*|.*[.?!]\\s+");
    private static final Pattern SENTENCE_END = Pattern.compile("[.?!]$");

    private AppliedTextInserter() {
    }

    // 짚은 문장만 바꾸고 같은 줄의 목록 기호와 앞뒤 문장은 그대로 둔다
    public static Optional<Replaced> replaceAnchor(String content, String sectionLabel, String anchorText, String appliedText) {
        return AnchorTextLocator.locate(content, sectionLabel, anchorText).map(located -> {
            int anchorEnd = located.start() + located.text().length();
            int lineEnd = lineEnd(content, anchorEnd);
            return new Replaced(content.substring(0, located.start()) + firstLine(appliedText)
                    + content.substring(anchorEnd, lineEnd) + belowLines(appliedText) + content.substring(lineEnd),
                    content.substring(lineStart(content, located.start()), lineEnd));
        });
    }

    // 넣은 문장이 그대로 남은 곳이 카드의 소제목 아래에 딱 한 곳일 때만 원래 문장으로 되돌린다.
    // 고쳐졌거나 똑같은 곳이 둘 이상이면 엉뚱한 문장을 바꿀 수 있어 되돌리지 않는다.
    // originalLine: 바꾸기 전 그 줄 전체. 다른 문장 속에 우연히 들어 있는 같은 글자를 걸러내는 데 쓴다
    public static Optional<String> restoreAnchor(String content, String sectionLabel, String anchorText,
                                                 String appliedText, String originalLine) {
        if (appliedText == null || appliedText.isBlank()) {
            return Optional.empty();
        }
        return AnchorTextLocator.locate(originalLine, null, anchorText).flatMap(original -> {
            String before = originalLine.substring(0, original.start());
            String after = originalLine.substring(original.start() + original.text().length());
            String first = firstLine(appliedText);
            String below = belowLines(appliedText);
            String restored = null;
            int from = Math.max(0, AnchorTextLocator.sectionStart(content, sectionLabel));
            for (int start = content.indexOf(first, from); start >= 0; start = content.indexOf(first, start + 1)) {
                int firstEnd = start + first.length();
                int lineEnd = lineEnd(content, firstEnd);
                int end = lineEnd + below.length();
                if (!content.startsWith(below, lineEnd) || (end < content.length() && content.charAt(end) != '\n')
                        || !isSamePlace(content.substring(lineStart(content, start), start), before,
                                first, content.substring(firstEnd, lineEnd), after)) {
                    continue;
                }
                if (restored != null) {
                    return Optional.empty();
                }
                restored = content.substring(0, start) + original.text() + content.substring(firstEnd, lineEnd) + content.substring(end);
            }
            return Optional.ofNullable(restored);
        });
    }

    // 앞뒤 글이 바꾸기 전과 같거나, 문장이 시작하고 끝나는 자리여야 한다
    // (같은 줄의 다른 문장은 그사이 고치거나 다른 카드가 바꿨을 수 있다)
    private static boolean isSamePlace(String before, String originalBefore, String sentence, String after, String originalAfter) {
        boolean startsHere = before.equals(originalBefore) || SENTENCE_START.matcher(before).matches();
        boolean endsHere = after.equals(originalAfter) || after.isBlank() || SENTENCE_END.matcher(sentence).find();
        return startsHere && endsHere;
    }

    private static int lineStart(String content, int from) {
        return content.lastIndexOf('\n', from - 1) + 1;
    }

    private static int lineEnd(String content, int from) {
        int index = content.indexOf('\n', from);
        return index < 0 ? content.length() : index;
    }

    private static String firstLine(String text) {
        return text.substring(0, lineEnd(text, 0));
    }

    // 둘째 줄부터 끝까지(앞의 줄바꿈 포함). 한 줄뿐이면 빈 문자열
    private static String belowLines(String text) {
        return text.substring(lineEnd(text, 0));
    }

    // content: 바뀐 본문, originalLine: 바꾸기 전 그 줄 전체(되돌릴 때 쓴다)
    public record Replaced(String content, String originalLine) {
    }

    // 삽입한 줄바꿈부터 마지막 줄 끝까지 일치해야 한다. 뒤에 사용자가 이어 쓴 내용도 보호한다.
    public static Optional<String> removeAfterAnchorLine(String content, String sectionLabel, String anchorText, String appliedText) {
        if (appliedText == null || appliedText.isBlank()) {
            return Optional.empty();
        }
        return AnchorTextLocator.locate(content, sectionLabel, anchorText).flatMap(located -> {
            int start = content.indexOf('\n', located.start() + located.text().length());
            String block = "\n" + appliedText;
            int end = start + block.length();
            if (start < 0 || !content.startsWith(block, start)
                    || (end < content.length() && content.charAt(end) != '\n')) {
                return Optional.empty();
            }
            return Optional.of(content.substring(0, start) + content.substring(end));
        });
    }

    // 같은 문장이 여러 장에 있으면 카드의 소제목 아래 문장을 기준으로 한다
    public static Optional<String> insertAfterAnchorLine(String content, String sectionLabel, String anchorText, String appliedText) {
        return AnchorTextLocator.locate(content, sectionLabel, anchorText)
                .map(located -> {
                    int anchorEnd = located.start() + located.text().length();
                    int lineEnd = content.indexOf('\n', anchorEnd);
                    if (lineEnd < 0) {
                        return content + "\n" + appliedText;
                    }
                    return content.substring(0, lineEnd) + "\n" + appliedText + content.substring(lineEnd);
                });
    }
}
