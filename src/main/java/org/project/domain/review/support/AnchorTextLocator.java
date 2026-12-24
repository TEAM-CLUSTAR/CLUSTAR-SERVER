package org.project.domain.review.support;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

// AI가 돌려준 문장(anchorText)을 본문에서 찾는다.
// 프롬프트로 "그대로 복사하라"고 해도 AI가 띄어쓰기·따옴표·말줄임표를 바꿔 올 때가 있어,
// 그 차이만 무시하고 비교한 뒤 본문에 실제로 적힌 문장을 돌려준다(글자가 다르면 못 찾음)
public final class AnchorTextLocator {

    // 비슷한 문장으로 인정할 최대 글자 차이와, 비교할 문장의 최소 길이(짧은 문장은 두 글자만 달라도 다른 문장이다)
    private static final int MAX_TYPOS = 2;
    private static final int MIN_SIMILAR_LENGTH = 15;
    // 목록 기호("-", "*", "1.")와 인용 기호를 뺀 줄의 내용
    private static final Pattern LINE = Pattern.compile("(?m)^[ \\t]*(?:(?:[-*>•]|\\d+[.)])[ \\t]+)*(\\S.*?)[ \\t]*$");

    private AnchorTextLocator() {
    }

    // locate로 못 찾은 AI의 문장이 본문의 한 줄과 거의 같으면(오타 수준) 본문에 적힌 줄을 돌려준다.
    // 숫자가 다르거나 비슷한 줄이 둘 이상이면 어느 문장인지 확실하지 않으므로 찾지 않는다.
    // 카드를 만들 때만 쓴다. 본문을 고칠 때는 엉뚱한 곳을 건드리지 않도록 locate만 쓴다
    public static Optional<Located> locateSimilar(String content, String anchor) {
        if (content == null || anchor == null || anchor.trim().length() < MIN_SIMILAR_LENGTH) {
            return Optional.empty();
        }
        String target = normalize(anchor.trim()).text();
        List<Located> similar = new ArrayList<>();
        Matcher matcher = LINE.matcher(content);
        while (matcher.find()) {
            String line = matcher.group(1);
            String candidate = normalize(line).text();
            if (!line.startsWith("#") && digits(candidate).equals(digits(target))
                    && Math.abs(candidate.length() - target.length()) <= MAX_TYPOS
                    && editDistance(candidate, target) <= MAX_TYPOS) {
                similar.add(new Located(line, matcher.start(1)));
            }
        }
        return similar.size() == 1 ? Optional.of(similar.get(0)) : Optional.empty();
    }

    private static String digits(String text) {
        return text.replaceAll("\\D+", " ").trim();
    }

    private static int editDistance(String a, String b) {
        int[] previous = new int[b.length() + 1];
        for (int j = 0; j <= b.length(); j++) {
            previous[j] = j;
        }
        for (int i = 1; i <= a.length(); i++) {
            int[] current = new int[b.length() + 1];
            current[0] = i;
            for (int j = 1; j <= b.length(); j++) {
                int replace = previous[j - 1] + (a.charAt(i - 1) == b.charAt(j - 1) ? 0 : 1);
                current[j] = Math.min(replace, Math.min(previous[j], current[j - 1]) + 1);
            }
            previous = current;
        }
        return previous[b.length()];
    }

    // 같은 문장이 여러 장에 있을 수 있어 AI가 적은 소제목 아래부터 먼저 찾는다.
    // 소제목이 없거나 그 아래에 문장이 없으면 본문 처음부터 찾는다
    public static Optional<Located> locate(String content, String sectionLabel, String anchor) {
        if (content == null || anchor == null || anchor.isBlank()) {
            return Optional.empty();
        }

        String trimmed = anchor.trim();
        int sectionStart = sectionStart(content, sectionLabel);
        if (sectionStart > 0) {
            Optional<Located> inSection = find(content, trimmed, sectionStart);
            if (inSection.isPresent()) {
                return inSection;
            }
        }
        return find(content, trimmed, 0);
    }

    // from 위치부터 가장 가까운 문장. 띄어쓰기·따옴표 차이를 무시하고 비교한다
    // (글자까지 같은 문장을 먼저 찾으면, 따옴표만 다른 소제목 아래 문장을 건너뛰고 뒤 장의 문장을 잡는다)
    private static Optional<Located> find(String content, String anchor, int from) {
        Normalized normalizedContent = normalize(content);
        String normalizedAnchor = normalize(anchor).text();
        if (normalizedAnchor.isEmpty()) {
            return Optional.empty();
        }
        List<Integer> origin = normalizedContent.originIndex();
        int index = normalizedContent.text().indexOf(normalizedAnchor);
        while (index >= 0 && origin.get(index) < from) {
            index = normalizedContent.text().indexOf(normalizedAnchor, index + 1);
        }
        if (index < 0) {
            return Optional.empty();
        }

        int start = origin.get(index);
        int end = origin.get(index + normalizedAnchor.length() - 1) + 1;
        return Optional.of(new Located(content.substring(start, end), start));
    }

    // 소제목 줄의 위치. 우선순위: 줄 전체가 소제목인 곳("## 운영") → 줄 첫머리로 시작하는 곳("## 운영 비용")
    // → 아무 데나 처음 나오는 곳. 못 찾으면 -1
    private static int sectionStart(String content, String sectionLabel) {
        if (sectionLabel == null || sectionLabel.isBlank()) {
            return -1;
        }
        String label = sectionLabel.trim();
        int lineHead = -1;
        for (int index = content.indexOf(label); index >= 0; index = content.indexOf(label, index + 1)) {
            if (!isLineHead(content, index)) {
                continue;
            }
            if (isLineEnd(content, index + label.length())) {
                return index;
            }
            if (lineHead < 0) {
                lineHead = index;
            }
        }
        return lineHead >= 0 ? lineHead : content.indexOf(label);
    }

    // index부터 줄 끝까지 공백뿐인지
    private static boolean isLineEnd(String content, int index) {
        for (int i = index; i < content.length() && content.charAt(i) != '\n'; i++) {
            if (!Character.isWhitespace(content.charAt(i))) {
                return false;
            }
        }
        return true;
    }

    private static boolean isLineHead(String content, int index) {
        for (int i = index - 1; i >= 0 && content.charAt(i) != '\n'; i--) {
            char c = content.charAt(i);
            if (!Character.isWhitespace(c) && c != '#') {
                return false;
            }
        }
        return true;
    }

    // 정규화: 연속 공백 → 공백 하나, 여러 모양의 따옴표 → ' 또는 ", 말줄임표 … → ...
    // 정규화된 글자마다 본문의 원래 위치를 기억해 둔다
    private static Normalized normalize(String text) {
        StringBuilder sb = new StringBuilder(text.length());
        List<Integer> origin = new ArrayList<>(text.length());
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (Character.isWhitespace(c)) {
                if (!sb.isEmpty() && sb.charAt(sb.length() - 1) == ' ') {
                    continue;
                }
                sb.append(' ');
                origin.add(i);
            } else if (c == '‘' || c == '’' || c == '‚' || c == '′') {
                sb.append('\'');
                origin.add(i);
            } else if (c == '“' || c == '”' || c == '„' || c == '″') {
                sb.append('"');
                origin.add(i);
            } else if (c == '…') {
                for (int k = 0; k < 3; k++) {
                    sb.append('.');
                    origin.add(i);
                }
            } else {
                sb.append(c);
                origin.add(i);
            }
        }
        return new Normalized(sb.toString(), origin);
    }

    // text: 본문에 실제로 적힌 문장, start: 본문에서의 시작 위치(본문 순서 정렬용)
    public record Located(String text, int start) {
    }

    private record Normalized(String text, List<Integer> originIndex) {
    }
}
