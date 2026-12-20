package org.project.domain.memo.service;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.project.domain.memo.dto.request.MemoCreateRequest;
import org.project.domain.memo.dto.response.MemoDetailResponse;
import org.project.domain.memo.dto.response.MemoDetailResponse.MemoTagInfo;
import org.project.domain.memo.dto.response.MemoDetailResponse.ParentTagInfo;
import org.project.domain.tag.entity.Tag;
import org.project.domain.tag.repository.TagRepository;
import org.project.domain.user.entity.User;
import org.project.domain.user.repository.UserRepository;
import org.project.global.config.vectorstore.TestVectorStoreConfig;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.ActiveProfiles;

import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest
@ActiveProfiles("test")
@Import(TestVectorStoreConfig.class)
@DisplayName("메모 상세 태그의 상위 태그 경로")
class MemoDetailTagPathTest {

    @Autowired private MemoService memoService;
    @Autowired private TagRepository tagRepository;
    @Autowired private UserRepository userRepository;

    private Long userId;

    @BeforeEach
    void setUp() {
        userId = userRepository.save(User.createSocialUser(
                "tag-path-" + UUID.randomUUID() + "@test.com",
                "태그유저",
                "profile.png",
                "google"
        )).getId();
    }

    // TagService.createTag의 최상위 태그 생성은 H2가 지원하지 않는 잠금 구문을 써서 직접 저장한다
    private Tag createTag(String name, Tag parent) {
        User user = userRepository.getReferenceById(userId);
        return tagRepository.save(parent == null ? Tag.create(name, user) : Tag.create(name, user, parent));
    }

    private Long createMemo(String... tagNames) {
        return memoService.createMemo(
                userId,
                new MemoCreateRequest("제목", "내용", List.of(tagNames), List.of(), List.of())
        ).memoId();
    }

    @Test
    @DisplayName("하위 태그만 붙여도 부모 태그가 함께 내려오고, 최상위 태그는 빈 목록이다")
    void 부모_태그_포함() {
        Tag dev = createTag("개발", null);
        Tag frontend = createTag("프론트엔드", dev);
        Tag research = createTag("리서치", null);
        Long memoId = createMemo("프론트엔드", "리서치");

        MemoDetailResponse response = memoService.getOneMemoDetail(userId, memoId);

        // 부모는 tagList에 따로 끼지 않고 하위 태그의 parentTags로만 내려온다
        assertThat(response.tagList()).extracting(MemoTagInfo::tagId).containsExactly(frontend.getId(), research.getId());
        assertThat(response.tagList().get(0).parentTags()).containsExactly(new ParentTagInfo(dev.getId(), "개발"));
        assertThat(response.tagList().get(1).parentTags()).isEmpty();
    }

    @Test
    @DisplayName("3단계 태그는 최상위 태그부터 순서대로 내려온다")
    void 손자_태그_경로_순서() {
        Tag dev = createTag("개발", null);
        Tag frontend = createTag("프론트엔드", dev);
        createTag("리액트", frontend);
        Long memoId = createMemo("리액트");

        MemoDetailResponse response = memoService.getOneMemoDetail(userId, memoId);

        assertThat(response.tagList()).singleElement()
                .satisfies(tag -> assertThat(tag.parentTags()).containsExactly(
                        new ParentTagInfo(dev.getId(), "개발"),
                        new ParentTagInfo(frontend.getId(), "프론트엔드")));
    }

    @Test
    @DisplayName("휴지통 상세에서도 부모 태그가 함께 내려온다")
    void 휴지통_상세_부모_태그_포함() {
        Tag dev = createTag("개발", null);
        createTag("프론트엔드", dev);
        Long memoId = createMemo("프론트엔드");
        memoService.deleteMemo(userId, memoId);

        MemoDetailResponse response = memoService.getTrashMemoDetail(userId, memoId);

        assertThat(response.tagList()).singleElement()
                .satisfies(tag -> assertThat(tag.parentTags())
                        .containsExactly(new ParentTagInfo(dev.getId(), "개발")));
    }
}
