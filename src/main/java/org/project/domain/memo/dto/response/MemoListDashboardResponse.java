package org.project.domain.memo.dto.response;

import io.swagger.v3.oas.annotations.media.Schema;
import org.project.domain.tag.dto.response.TagType;
import org.project.domain.tag.entity.Tag;
import org.project.domain.memo.entity.Memo;
import org.project.global.util.MemoContentUtils;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

@Schema(requiredProperties = {"totalCount", "memos"})
public record MemoListDashboardResponse(
        long totalCount,
        List<MemoDashboardResponse> memos
) {

    public static MemoListDashboardResponse from(long totalCount, List<MemoDashboardResponse> memos
                                                 ) {
        return new MemoListDashboardResponse(totalCount, memos);
    }

    /**
     * 대시보드용 메모 응답
     */
    @Schema(requiredProperties = {"memoId", "title", "content", "representativeImageUrl", "imageCount", "fileCount", "isPinned", "isAiGenerated", "isNew", "createdAt", "updatedAt", "tagList"})
    public record MemoDashboardResponse(
            Long memoId,
            String title,
            String content,

            // 대표 이미지 (priority 가장 낮은 1개, presigned URL)
            @Schema(nullable = true)
            String representativeImageUrl,

            // 이미지 / 파일 개수
            int imageCount,
            int fileCount,

            Boolean isPinned,
            Boolean isAiGenerated,
            Boolean isNew,
            LocalDateTime createdAt,
            @Schema(description = "메모 마지막 수정 시각")
            LocalDateTime updatedAt,
            @Schema(nullable = true, description = "마지막 열람 시각. 다음 페이지 조회 시 cursorLastViewedAt에 전달합니다.")
            LocalDateTime lastViewedAt,

            List<TagResponse> tagList
    ) {

        public MemoDashboardResponse(
                Long memoId, String title, String content, String representativeImageUrl,
                int imageCount, int fileCount, Boolean isPinned, Boolean isAiGenerated,
                Boolean isNew, LocalDateTime createdAt, List<TagResponse> tagList
        ) {
            this(memoId, title, content, representativeImageUrl, imageCount, fileCount,
                    isPinned, isAiGenerated, isNew, createdAt, createdAt, null, tagList);
        }

        public MemoDashboardResponse(
                Long memoId, String title, String content, String representativeImageUrl,
                int imageCount, int fileCount, Boolean isPinned, Boolean isAiGenerated,
                Boolean isNew, LocalDateTime createdAt, LocalDateTime lastViewedAt,
                List<TagResponse> tagList
        ) {
            this(memoId, title, content, representativeImageUrl, imageCount, fileCount,
                    isPinned, isAiGenerated, isNew, createdAt, createdAt, lastViewedAt, tagList);
        }

        /**
         * 엔티티 → DTO 변환
         * (presigned URL, count 값은 Service에서 계산 후 주입)
         */
        public static MemoDashboardResponse of(
                Memo memo,
                String content,
                String representativeImageUrl,
                int imageCount,
                int fileCount
        ) {
            return new MemoDashboardResponse(
                    memo.getId(),
                    memo.getTitle(),
                    MemoContentUtils.truncateForDashboard(content),
                    representativeImageUrl,
                    imageCount,
                    fileCount,
                    memo.getIsPinned(),
                    memo.getIsAiGenerated(),
                    memo.getIsNew(),
                    memo.getCreatedAt(),
                    memo.getUpdatedAt(),
                    memo.getLastViewedAt(),
                    TagResponse.forMemo(memo)
            );
        }
    }

    /**
     * 태그 응답
     */
    @Schema(requiredProperties = {"tagId", "name", "color", "type"})
    public record TagResponse(
            @Schema(nullable = true, description = "일반 태그 ID. AI 표시 태그는 null입니다.")
            Long tagId,
            String name,
            String color,
            TagType type
    ) {

        public static List<TagResponse> forMemo(Memo memo) {
            List<TagResponse> tags = new ArrayList<>();
            aiTagOf(memo).ifPresent(tags::add);
            memo.getMemoTags().forEach(link -> tags.add(from(link.getTag())));
            return tags;
        }

        // AI 메모에만 붙는 표시용 태그 (DB에 없는 태그라 tagId가 null)
        static Optional<TagResponse> aiTagOf(Memo memo) {
            if (!Boolean.TRUE.equals(memo.getIsAiGenerated())) {
                return Optional.empty();
            }
            String name = memo.getAiOption() == null ? "AI 결과물" : switch (memo.getAiOption()) {
                case SUMMARY -> "요약";
                case STRUCTURE -> "구조화";
                case MERGE, DEFAULT -> "정리";
            };
            return Optional.of(new TagResponse(null, name, "grey", TagType.AI));
        }

        public static TagResponse from(Tag tag) {
            return new TagResponse(
                    tag.getId(),
                    tag.getName(),
                    tag.getColor(),
                    TagType.NORMAL
            );
        }
    }
}
