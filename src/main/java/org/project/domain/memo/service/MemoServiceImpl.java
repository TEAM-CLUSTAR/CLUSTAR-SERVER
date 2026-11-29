package org.project.domain.memo.service;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.project.domain.tag.entity.Tag;
import org.project.domain.tag.repository.TagRepository;
import org.project.domain.memo.config.MemoRecommendationProperties;
import org.project.domain.memo.config.MemoSearchProperties;
import org.project.domain.memo.config.MemoTrashProperties;
import org.project.domain.memo.dto.request.MemoAiCreateRequest;
import org.project.domain.memo.dto.request.MemoCreateRequest;
import org.project.domain.memo.dto.request.MemoPresignedUrlRequest;
import org.project.domain.memo.dto.request.MemoUpdateRequest;
import org.project.domain.memo.dto.response.*;
import org.project.domain.memo.entity.Memo;
import org.project.domain.memo.entity.MemoFile;
import org.project.domain.memo.entity.MemoImage;
import org.project.domain.memo.entity.MemoTag;
import org.project.domain.memo.entity.SourceMemoSnapshot;
import org.project.domain.memo.event.MemoAttachmentsRemovedEvent;
import org.project.domain.memo.event.MemoFileCreatedEvent;
import org.project.domain.memo.event.MemoImageCreatedEvent;
import org.project.domain.memo.event.MemoPurgedEvent;
import org.project.domain.memo.event.MemoTextCreatedEvent;
import org.project.domain.memo.event.MemoTextUpdatedEvent;
import org.project.domain.memo.repository.MemoFileRepository;
import org.project.domain.memo.repository.MemoImageRepository;
import org.project.domain.memo.repository.MemoTagRepository;
import org.project.domain.memo.repository.MemoRepository;
import org.project.domain.ai.rag.E.retrieve.search.MemoSearchVectorRetriever;
import org.project.domain.memo.dto.request.MemoRecommendationRequest;
import org.project.domain.memo.dto.response.MemoRecommendationItemResponse;
import org.project.domain.memo.dto.response.MemoRecommendationResponse;
import org.project.domain.memo.repository.VectorStoreRepository;
import org.project.domain.user.entity.User;
import org.project.domain.user.repository.UserRepository;
import org.project.global.exception.domainException.MemoException;
import org.project.global.exception.domainException.UserException;
import org.project.global.exception.errorcode.MemoErrorCode;
import org.project.global.exception.errorcode.UserErrorCode;
import org.project.global.util.FileSizeUtil;
import org.project.global.util.MarkdownUtil;
import org.project.global.util.S3KeyUtil;
import org.project.global.util.S3Util;
import org.project.global.util.SearchQueryTokenizer;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.Executor;
import java.util.function.Function;
import java.util.stream.Collectors;

@Slf4j
@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class MemoServiceImpl implements MemoService {

    private final MemoRepository memoRepository;
    private final UserRepository userRepository;
    private final TagRepository tagRepository;

    private final MemoImageRepository memoImageRepository;
    private final MemoFileRepository memoFileRepository;
    private final MemoTagRepository memoTagRepository;

    private final S3KeyUtil s3KeyUtil;
    private final S3Util s3Util;

    // S3 왕복을 트랜잭션 밖에서 끝내기 위해, 쓰기 구간만 명시적으로 트랜잭션에 넣는다.
    private final TransactionTemplate transactionTemplate;

    private final ApplicationEventPublisher eventPublisher;
    private final MemoSearchVectorRetriever memoSearchVectorRetriever;
    private final VectorStoreRepository vectorStoreRepository;
    private final MemoRecommendationProperties memoRecommendationProperties;
    private final MemoSearchProperties memoSearchProperties;
    private final MemoTrashProperties memoTrashProperties;

    @Autowired
    @Qualifier("ioExecutor")
    private Executor ioExecutor;

    private static final int MAX_IMAGE_COUNT = 5;
    private static final int MAX_FILE_COUNT = 5;
    private static final long MAX_IMAGE_BYTES = 5L * 1024 * 1024;
    private static final long MAX_FILE_BYTES = 10L * 1024 * 1024;

    // 확장자는 발급 시점에 받은 값이 그대로 s3Key에 박히고, 저장 시 그 키에서 다시 읽어 쓴다.
    // 따라서 허용 목록을 여기서 막아야 이후 단계 전체가 신뢰 가능해진다.
    // 이미지 목록은 OCR이 mimeType을 판별할 수 있는 형식과 일치시킨다(MemoImageBinaryLoader).
    private static final Set<String> ALLOWED_IMAGE_EXTENSIONS =
            Set.of("png", "jpg", "jpeg", "webp", "gif");
    // 파일은 Tika가 본문을 뽑아 임베딩한다. 목록에 없는 확장자는 업로드 자체가 막히므로,
    // 파싱이 안 되더라도(예: hwp) 사용자가 첨부할 법한 문서 형식은 허용해 둔다.
    private static final Set<String> ALLOWED_FILE_EXTENSIONS = Set.of(
            "pdf", "txt", "md", "csv", "rtf",
            "doc", "docx", "ppt", "pptx", "xls", "xlsx",
            "hwp", "hwpx",
            "odt", "ods", "odp"
    );

    public MemoPresignedUrlResponse issuePresignedUrls(
            Long userId,
            MemoPresignedUrlRequest request
    ) {
        validateImageCount(request.images());
        validateFileCount(request.files());
        validateBytes(request.images(), MemoPresignedUrlRequest.UploadRequest::bytes, MAX_IMAGE_BYTES, MemoErrorCode.IMAGE_TOO_LARGE);
        validateBytes(request.files(), MemoPresignedUrlRequest.UploadRequest::bytes, MAX_FILE_BYTES, MemoErrorCode.FILE_TOO_LARGE);
        validateExtensions(request.images(), ALLOWED_IMAGE_EXTENSIONS);
        validateExtensions(request.files(), ALLOWED_FILE_EXTENSIONS);

        List<MemoPresignedUrlResponse.PresignedUrlResponse> imageUrls =
                request.images().stream()
                        .map(r -> s3Util.createPresignedPutUrl(
                                userId,
                                "memo-image",
                                r.extension(),
                                r.bytes(),
                                r.priority()
                        ))
                        .toList();

        List<MemoPresignedUrlResponse.PresignedUrlResponse> fileUrls =
                request.files().stream()
                        .map(r -> s3Util.createPresignedPutUrl(
                                userId,
                                "memo-file",
                                r.extension(),
                                r.bytes(),
                                r.priority()
                        ))
                        .toList();

        return new MemoPresignedUrlResponse(imageUrls, fileUrls);
    }

    /**
     * DB가 필요 없는 검증(개수·S3 실제 객체 확인)을 먼저 끝내고, 쓰기 구간만 트랜잭션으로 감싼다.
     * S3 HeadObject는 네트워크 왕복이라, 트랜잭션 안에 두면 그 시간만큼 DB 커넥션을 점유한다.
     * NOT_SUPPORTED는 클래스 레벨 @Transactional(readOnly = true)이 이 메서드에 걸리는 것을 막는다.
     */
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    @Override
    public MemoResponse createMemo(Long userId, MemoCreateRequest request) {

        validateImageCount(request.images());
        validateFileCount(request.files());
        Map<String, Long> actualBytesByKey = validateUploadedMedia(userId, request);

        return transactionTemplate.execute(status -> createMemoInTx(userId, request, actualBytesByKey));
    }

    private MemoResponse createMemoInTx(
            Long userId,
            MemoCreateRequest request,
            Map<String, Long> actualBytesByKey
    ) {
        // 사용자 조회
        User user = getUserOrThrow(userId);

        // 메모 생성
        Memo memo = Memo.createMemo(
                request.title(),
                request.content(),
                user
        );

        // 태그 처리 (중복 제거 + 우선순위)
        syncTags(memo, request.tagNames(), user);

        // 메모 저장
        Memo savedMemo = memoRepository.save(memo);

        eventPublisher.publishEvent(
                new MemoTextCreatedEvent(
                        savedMemo.getId(),
                        userId
                )
        );

        // 이미지 메타데이터 저장 (optional)
        saveMemoImages(savedMemo, request.images(), userId, actualBytesByKey);

        // 파일 메타데이터 저장 (optional)
        saveMemoFiles(savedMemo, request.files(), userId, actualBytesByKey);

        return MemoResponse.from(savedMemo);
    }

    /**
     * createMemo와 같은 이유로 검증(요청 형태·S3 실제 객체)을 트랜잭션 밖에서 먼저 수행한다.
     * 형태 검증을 S3 검증보다 앞에 두어야 기존 에러코드(INVALID_ATTACHMENT_EDIT 등)가 유지된다.
     */
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    @Override
    public MemoResponse updateMemo(Long userId, Long memoId, MemoUpdateRequest request) {

        validateImageEditShape(request.images());
        validateFileEditShape(request.files());

        // 이미지·파일 신규 키를 한 번에 검증한다 (S3 왕복 1회)
        Map<String, Long> actualBytesByKey = validateUploadedMedia(
                userId,
                newAttachmentKeys(request.images(),
                        MemoUpdateRequest.ImageEdit::imageId, MemoUpdateRequest.ImageEdit::s3Key),
                newAttachmentKeys(request.files(),
                        MemoUpdateRequest.FileEdit::fileId, MemoUpdateRequest.FileEdit::s3Key)
        );

        return transactionTemplate.execute(
                status -> updateMemoInTx(userId, memoId, request, actualBytesByKey));
    }

    private MemoResponse updateMemoInTx(
            Long userId,
            Long memoId,
            MemoUpdateRequest request,
            Map<String, Long> actualBytesByKey
    ) {
        Memo memo = getMemoOrThrow(memoId);
        checkMyMemo(memo, userId);

        User user = memo.getUser();

        // 1) 제목/본문 — 실제로 바뀐 경우에만 재임베딩 (임베딩 쿼터 절약)
        boolean textChanged = !Objects.equals(memo.getTitle(), request.title())
                || !Objects.equals(memo.getContent(), request.content());
        memo.update(request.title(), request.content());

        // 2) 태그 — 최종 상태가 현재와 다를 때만 교체 (자동저장 시 불필요한 삭제/재생성·updatedAt 갱신 방지)
        //    순서=우선순위라 순서 민감 비교. 태그는 임베딩에 영향 없음.
        List<String> currentTagNames = memo.getTags().stream().map(Tag::getName).toList();
        if (!currentTagNames.equals(request.tagNames())) {
            syncTags(memo, request.tagNames(), user);
        }

        // 3) 첨부(이미지/파일) diff — 유지/추가/삭제
        RemovedMedia removedImages = applyImageEdits(memo, request.images(), userId, actualBytesByKey);
        RemovedMedia removedFiles = applyFileEdits(memo, request.files(), userId, actualBytesByKey);

        // 4) updatedAt을 응답에 반영하기 위해 flush (dirty checking → @LastModifiedDate 발동)
        memoRepository.flush();

        // 5) 커밋 후 후속 처리 이벤트 발행
        if (textChanged) {
            eventPublisher.publishEvent(new MemoTextUpdatedEvent(memoId, userId));
        }
        if (!removedImages.isEmpty() || !removedFiles.isEmpty()) {
            eventPublisher.publishEvent(new MemoAttachmentsRemovedEvent(
                    memoId,
                    removedImages.ids(), removedFiles.ids(),
                    removedImages.keys(), removedFiles.keys()
            ));
        }

        return MemoResponse.from(memo);
    }

    // 첨부 diff로 제거된 대상의 식별자/키 모음 (제거 이벤트 payload용)
    private record RemovedMedia(List<Long> ids, List<String> keys) {
        static RemovedMedia empty() {
            return new RemovedMedia(List.of(), List.of());
        }

        boolean isEmpty() {
            return ids.isEmpty();
        }
    }

    // 이미지 최종 상태를 현재 메모와 비교해 유지/추가/삭제 반영. 반환=삭제된 이미지 정보. (edits는 @NotNull 보장)
    private RemovedMedia applyImageEdits(
            Memo memo,
            List<MemoUpdateRequest.ImageEdit> edits,
            Long userId,
            Map<String, Long> actualBytesByKey
    ) {
        // 요청 형태·개수 검증과 S3 확인은 트랜잭션 밖(updateMemo)에서 이미 끝났다.
        Map<Long, MemoImage> existingById = memo.getMemoImages().stream()
                .collect(Collectors.toMap(MemoImage::getId, Function.identity()));

        List<MemoUpdateRequest.ImageEdit> keepEdits = edits.stream()
                .filter(e -> e.imageId() != null)
                .toList();
        List<MemoUpdateRequest.ImageEdit> addEdits = edits.stream()
                .filter(e -> e.imageId() == null)
                .toList();

        // 유지 대상이 실제 이 메모의 이미지인지 검증 (남의/없는 이미지 유지 요청 방지)
        for (MemoUpdateRequest.ImageEdit keep : keepEdits) {
            if (!existingById.containsKey(keep.imageId())) {
                throw new MemoException(MemoErrorCode.MEMO_IMAGE_NOT_FOUND);
            }
        }

        // 유지 이미지 우선순위 갱신
        keepEdits.forEach(e -> existingById.get(e.imageId()).updatePriority(e.priority()));

        // 삭제 = 기존 - 유지
        Set<Long> keepIds = keepEdits.stream()
                .map(MemoUpdateRequest.ImageEdit::imageId)
                .collect(Collectors.toSet());
        List<MemoImage> toRemove = memo.getMemoImages().stream()
                .filter(mi -> !keepIds.contains(mi.getId()))
                .toList();
        List<Long> removedIds = toRemove.stream().map(MemoImage::getId).toList();
        List<String> removedKeys = toRemove.stream().map(MemoImage::getImageS3Key).toList();
        if (!removedIds.isEmpty()) {
            memoImageRepository.deleteAllByIdInBatch(removedIds);
        }

        // 추가 저장 + 임베딩 이벤트 (신규 첨부만 재임베딩)
        if (!addEdits.isEmpty()) {
            List<MemoImage> added = addEdits.stream()
                    .map(e -> createMemoImageFromEdit(memo, e, actualBytesByKey.get(e.s3Key())))
                    .toList();
            memoImageRepository.saveAll(added);
            eventPublisher.publishEvent(new MemoImageCreatedEvent(
                    memo.getId(), userId,
                    added.stream().map(MemoImage::getId).toList()
            ));
        }

        return new RemovedMedia(removedIds, removedKeys);
    }

    private MemoImage createMemoImageFromEdit(Memo memo, MemoUpdateRequest.ImageEdit edit, Long actualBytes) {
        return MemoImage.builder()
                .memo(memo)
                .imageS3Key(edit.s3Key())
                .imageName(edit.imageName())
                .imageBytes(actualBytes)
                .imageExtension(s3KeyUtil.extractExtension(edit.s3Key()))
                .imagePriority(edit.priority())
                .build();
    }

    // 파일 최종 상태를 현재 메모와 비교해 유지/추가/삭제 반영. 반환=삭제된 파일 정보. (edits는 @NotNull 보장)
    private RemovedMedia applyFileEdits(
            Memo memo,
            List<MemoUpdateRequest.FileEdit> edits,
            Long userId,
            Map<String, Long> actualBytesByKey
    ) {
        // 요청 형태·개수 검증과 S3 확인은 트랜잭션 밖(updateMemo)에서 이미 끝났다.
        Map<Long, MemoFile> existingById = memo.getMemoFiles().stream()
                .collect(Collectors.toMap(MemoFile::getId, Function.identity()));

        List<MemoUpdateRequest.FileEdit> keepEdits = edits.stream()
                .filter(e -> e.fileId() != null)
                .toList();
        List<MemoUpdateRequest.FileEdit> addEdits = edits.stream()
                .filter(e -> e.fileId() == null)
                .toList();

        for (MemoUpdateRequest.FileEdit keep : keepEdits) {
            if (!existingById.containsKey(keep.fileId())) {
                throw new MemoException(MemoErrorCode.MEMO_FILE_NOT_FOUND);
            }
        }

        keepEdits.forEach(e -> existingById.get(e.fileId()).updatePriority(e.priority()));

        Set<Long> keepIds = keepEdits.stream()
                .map(MemoUpdateRequest.FileEdit::fileId)
                .collect(Collectors.toSet());
        List<MemoFile> toRemove = memo.getMemoFiles().stream()
                .filter(mf -> !keepIds.contains(mf.getId()))
                .toList();
        List<Long> removedIds = toRemove.stream().map(MemoFile::getId).toList();
        List<String> removedKeys = toRemove.stream().map(MemoFile::getFileS3Key).toList();
        if (!removedIds.isEmpty()) {
            memoFileRepository.deleteAllByIdInBatch(removedIds);
        }

        if (!addEdits.isEmpty()) {
            List<MemoFile> added = addEdits.stream()
                    .map(e -> createMemoFileFromEdit(memo, e, actualBytesByKey.get(e.s3Key())))
                    .toList();
            memoFileRepository.saveAll(added);
            eventPublisher.publishEvent(new MemoFileCreatedEvent(
                    memo.getId(), userId,
                    added.stream().map(MemoFile::getId).toList()
            ));
        }

        return new RemovedMedia(removedIds, removedKeys);
    }

    private MemoFile createMemoFileFromEdit(Memo memo, MemoUpdateRequest.FileEdit edit, Long actualBytes) {
        return MemoFile.builder()
                .memo(memo)
                .fileS3Key(edit.s3Key())
                .fileName(edit.fileName())
                .fileBytes(actualBytes)
                .fileExtension(s3KeyUtil.extractExtension(edit.s3Key()))
                .filePriority(edit.priority())
                .build();
    }

    @Transactional
    @Override
    public MemoResponse createAiMemo(Long userId, MemoAiCreateRequest request) {

        User user = getUserOrThrow(userId);

        List<Long> sourceMemoIds = request.sourceMemoIds().stream()
                .distinct()
                .toList();

        List<Memo> sourceMemos =
                memoRepository.findByIdInWithTagsAndNotDeleted(userId, sourceMemoIds);

        validateSourceMemos(userId, sourceMemoIds, sourceMemos);

        // 원본이 나중에 영구 삭제돼도 제목을 보여줄 수 있도록 요청 순서대로 ID·제목을 함께 저장
        Map<Long, String> titleById = sourceMemos.stream()
                .collect(Collectors.toMap(Memo::getId, Memo::getTitle));
        List<SourceMemoSnapshot> sources = sourceMemoIds.stream()
                .map(id -> new SourceMemoSnapshot(id, titleById.get(id)))
                .toList();

        Memo memo = Memo.createAiMemo(
                request.title(),
                request.content(),
                user,
                sources,
                request.option()
        );

        syncTags(memo, resolveCommonTagNames(sourceMemos), user);

        Memo savedMemo = memoRepository.save(memo);

        eventPublisher.publishEvent(
                new MemoTextCreatedEvent(
                        savedMemo.getId(),
                        userId
                )
        );

        return MemoResponse.from(savedMemo);
    }

    @Transactional(readOnly = true)
    @Override
    public MemoListDashboardResponse getMemosWithMedia(
            Long userId,
            List<Long> tagIds,
            LocalDateTime cursorLastViewedAt,
            Long cursorMemoId,
            int size
    ) {

        long totalCount;

        if(tagIds == null || tagIds.isEmpty()) {
            totalCount = memoRepository.countAllMemos(userId);
        } else {
            totalCount = memoRepository.countMemosByTags(userId, tagIds);
        }

        // 메모 조회 (기존 로직 재사용)
        List<Memo> memos = memoRepository.findMemos(
                userId,
                tagIds,
                cursorLastViewedAt,
                cursorMemoId,
                PageRequest.of(0, size)
        );

        if (memos.isEmpty()) {
            return MemoListDashboardResponse.from(totalCount, List.of());
        }

        // memoId 목록 추출
        List<Long> memoIds = memos.stream()
                .map(Memo::getId)
                .toList();

        // 이미지 / 파일: 대표 이미지 s3Key + 개수만 조회 (전체 엔티티 조회 대신 프로젝션)
        Map<Long, String> representativeImageS3KeyMap = memoImageRepository.findRepresentativeImageS3Keys(memoIds);
        Map<Long, Long> imageCountMap = memoImageRepository.countImagesByMemoId(memoIds);
        Map<Long, Long> fileCountMap = memoFileRepository.countFilesByMemoId(memoIds);

        // 응답 조립
        List<MemoListDashboardResponse.MemoDashboardResponse> responses =
                memos.stream()
                        .map(memo -> mapToDashboardResponse(memo, representativeImageS3KeyMap, imageCountMap, fileCountMap))
                        .toList();

        return MemoListDashboardResponse.from(totalCount, responses);
    }

    @Transactional(readOnly = true)
    @Override
    public MemoListDashboardResponse getAiMemosWithMedia(
            Long userId,
            List<Long> tagIds,
            LocalDateTime cursorLastViewedAt,
            Long cursorMemoId,
            int size
    ) {

        long totalCount;

        if(tagIds == null || tagIds.isEmpty()) {
            totalCount = memoRepository.countAllMemos(userId);
        } else {
            totalCount = memoRepository.countMemosByTags(userId, tagIds);
        }

        // 메모 조회 (기존 로직 재사용)
        List<Memo> memos = memoRepository.findAiMemos(
                userId,
                tagIds,
                cursorLastViewedAt,
                cursorMemoId,
                PageRequest.of(0, size)
        );

        if (memos.isEmpty()) {
            return MemoListDashboardResponse.from(totalCount, List.of());
        }

        // memoId 목록 추출
        List<Long> memoIds = memos.stream()
                .map(Memo::getId)
                .toList();

        // 이미지 / 파일: 대표 이미지 s3Key + 개수만 조회 (전체 엔티티 조회 대신 프로젝션)
        Map<Long, String> representativeImageS3KeyMap = memoImageRepository.findRepresentativeImageS3Keys(memoIds);
        Map<Long, Long> imageCountMap = memoImageRepository.countImagesByMemoId(memoIds);
        Map<Long, Long> fileCountMap = memoFileRepository.countFilesByMemoId(memoIds);

        // 응답 조립
        List<MemoListDashboardResponse.MemoDashboardResponse> responses =
                memos.stream()
                        .map(memo -> mapToDashboardResponse(memo, representativeImageS3KeyMap, imageCountMap, fileCountMap))
                        .toList();

        return MemoListDashboardResponse.from(totalCount, responses);
    }

    @Override
    @Transactional
    public MemoDetailResponse getOneMemoDetail(Long userId, Long memoId) {

        Memo memo = getMemoOrThrow(memoId);

        // 본인 메모가 아니면 예외
        checkMyMemo(memo, userId);

        MemoDetailResponse response = toDetailResponse(memo);

        // 열람 기록은 전용 UPDATE로 (dirty checking 회피 → updatedAt이 열람으로 오염되지 않음)
        memoRepository.touchViewed(memoId, LocalDateTime.now());

        return response;
    }

    // 상세 응답 조립 (이미지/파일 presigned URL + AI 메모의 원본 목록). 일반 상세와 휴지통 상세가 공용으로 쓴다.
    private MemoDetailResponse toDetailResponse(Memo memo) {
        List<MemoDetailResponse.ImageInfo> images = mapToImageInfos(memo.getMemoImages());
        List<MemoDetailResponse.FileInfo> files = mapToFileInfos(memo.getMemoFiles());

        return MemoDetailResponse.from(
                memo,
                images,
                files,
                resolveSourceMemos(memo)
        );
    }

    // AI 메모의 원본마다 현재 상태를 판별한다 (생성 시 순서 유지).
    // 정상·휴지통이면 지금 제목, 영구 삭제(행 없음)면 생성 시점에 저장해 둔 제목을 쓴다.
    private List<MemoDetailResponse.SourceMemoInfo> resolveSourceMemos(Memo memo) {
        if (!Boolean.TRUE.equals(memo.getIsAiGenerated())) {
            return List.of();
        }

        // 스냅샷이 없는 예전 AI 메모는 source의 ID만으로 판별한다(영구 삭제된 원본은 제목 없음)
        List<SourceMemoSnapshot> sources = !memo.getSourceSnapshots().isEmpty()
                ? memo.getSourceSnapshots()
                : parseSourceIds(memo.getSource()).stream()
                        .map(id -> new SourceMemoSnapshot(id, null))
                        .toList();
        if (sources.isEmpty()) {
            return List.of();
        }

        // 휴지통 메모도 함께 조회해야 하므로 삭제 여부와 무관하게 조회
        Map<Long, Memo> currentById = memoRepository.findAllById(
                        sources.stream().map(SourceMemoSnapshot::memoId).toList()).stream()
                .collect(Collectors.toMap(Memo::getId, Function.identity()));

        return sources.stream()
                .map(source -> {
                    Memo current = currentById.get(source.memoId());
                    if (current == null) {
                        return new MemoDetailResponse.SourceMemoInfo(
                                source.memoId(), source.title(), MemoDetailResponse.SourceMemoStatus.DELETED);
                    }
                    MemoDetailResponse.SourceMemoStatus status = Boolean.TRUE.equals(current.getIsDeleted())
                            ? MemoDetailResponse.SourceMemoStatus.TRASHED
                            : MemoDetailResponse.SourceMemoStatus.ACTIVE;
                    return new MemoDetailResponse.SourceMemoInfo(current.getId(), current.getTitle(), status);
                })
                .toList();
    }

    @Override
    public MemoStructureListResponse getStructureMemo(Long userId){
        // 메모 + 태그 한번에 조회
        List<Memo> memos = memoRepository.findAllByUserIdWithTagsOrderByLastViewedAt(userId);

        List<MemoStructureResponse> responses = memos.stream()
                .map(memo -> MemoStructureResponse.from(memo, MarkdownUtil.strip(memo.getContent())))
                .toList();

        return MemoStructureListResponse.from(responses);
    }

    @Override
    @Transactional
    public void deleteMemo(Long userId, Long memoId) {

        Memo memo = getMemoOrThrow(memoId);

        // 본인 메모가 아니면 예외
        checkMyMemo(memo, userId);

        // 휴지통으로 옮기기만 한다. 태그/첨부/S3/벡터는 복원에 대비해 그대로 두고 영구 삭제 때 정리한다.
        memoRepository.moveToTrash(memoId, LocalDateTime.now());
    }


    // 병렬 검색을 join()으로 기다리는 동안 읽기 트랜잭션이 커넥션을 점유하지 않도록 트랜잭션에서 분리
    // (조회 결과는 fetch join으로 태그까지 로드되므로 트랜잭션 밖에서 접근해도 안전)
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    @Override
    public MemoSearchResponse searchMemos(Long userId, String query) {
        if (query == null || query.isBlank()) {
            throw new MemoException(MemoErrorCode.EMPTY_SEARCH_QUERY);
        }

        // 시간 단서("지난주에 쓴" 등)는 날짜 조건으로 바꾸고 남은 말로 검색
        SearchTimeCueParser.ParsedQuery parsed = SearchTimeCueParser.parse(query, LocalDate.now());
        String searchText = parsed.text();
        LocalDateTime from = parsed.from() == null ? null : parsed.from().atStartOfDay();
        LocalDateTime to = parsed.toExclusive() == null ? null : parsed.toExclusive().atStartOfDay();
        int maxTotal = memoSearchProperties.getMaxTotalResults();

        // 시간 단서만 있으면("어제 쓴 메모") 해당 기간의 메모를 작성일순으로 반환
        if (parsed.hasCue() && !SearchQueryTokenizer.hasSearchableToken(searchText)) {
            List<MemoSearchItemResponse> listed = memoRepository
                    .findByCreatedAtRange(userId, from, to, parsed.order() == SearchTimeCueParser.DateOrder.EARLIEST, maxTotal)
                    .stream()
                    .map(memo -> MemoSearchItemResponse.from(memo, SearchType.TEXT))
                    .toList();
            return MemoSearchResponse.of(listed, listed.isEmpty() ? "검색 결과가 없어요." : null);
        }

        // 텍스트 검색과 의미 검색을 병렬로 수행 (한쪽이 실패해도 다른 쪽 결과는 반환)
        CompletableFuture<List<Memo>> textFuture = CompletableFuture.supplyAsync(
                () -> {
                    try {
                        return memoRepository.searchByText(userId, searchText, from, to);
                    } catch (Exception e) {
                        log.warn("[Search] 텍스트 검색 실패, 의미 검색 결과만 반환합니다. userId={} errorType={}",
                                userId, e.getClass().getSimpleName());
                        return List.<Memo>of();
                    }
                }, ioExecutor
        );
        CompletableFuture<List<Memo>> vectorFuture = CompletableFuture.supplyAsync(
                () -> {
                    try {
                        // 날짜 조건이 있으면 그 기간의 메모만 후보로 삼음
                        List<Long> candidateIds = parsed.hasRange() ? memoRepository.findIdsByCreatedAtRange(userId, from, to) : null;
                        return memoSearchVectorRetriever.retrieve(userId, searchText, candidateIds);
                    } catch (Exception e) {
                        log.warn("[Search] 의미 검색 실패, 텍스트 검색 결과만 반환합니다. userId={} errorType={}",
                                userId, e.getClass().getSimpleName());
                        return List.<Memo>of();
                    }
                }, ioExecutor
        );

        CompletableFuture.allOf(textFuture, vectorFuture).join();

        List<Memo> textResults = textFuture.join();
        List<Memo> vectorResults = vectorFuture.join();

        // 텍스트 결과를 강한 일치와 약한 일치로 분리
        List<String> tokens = SearchQueryTokenizer.tokenize(searchText);
        double minCoverage = memoSearchProperties.getTextStrongTokenCoverage();
        List<Memo> strongTextResults = new ArrayList<>();
        List<Memo> weakTextResults = new ArrayList<>();
        for (Memo memo : textResults) {
            if (MemoTextMatcher.isStrongMatch(memo, tokens, minCoverage)) {
                strongTextResults.add(memo);
            } else {
                weakTextResults.add(memo);
            }
        }

        Set<Long> seenIds = new HashSet<>();
        List<MemoSearchItemResponse> results = new ArrayList<>();
        if (parsed.order() == SearchTimeCueParser.DateOrder.NONE) {
            // 강한 텍스트 → 의미 → 약한 텍스트 순으로 채움 (구간별·전체 상한, 중복 제거)
            appendResults(results, seenIds, strongTextResults, SearchType.TEXT,
                    memoSearchProperties.getTextStrongMaxResults(), maxTotal);
            appendResults(results, seenIds, vectorResults, SearchType.SEMANTIC,
                    memoSearchProperties.getMaxMemoResults(), maxTotal);
        } else {
            // 처음/최근 요구는 구간별 상한으로 자르면 대상 메모가 빠질 수 있어, 합쳐서 날짜순 정렬 후 전체 상한만 적용
            appendByCreatedAt(results, seenIds, strongTextResults, vectorResults,
                    parsed.order() == SearchTimeCueParser.DateOrder.EARLIEST, maxTotal);
        }

        // 약한 일치는 앞 결과를 보충할 때만 붙임 (없는 걸 찾을 때 엉뚱한 메모가 나오는 것 방지)
        // 날짜 조건이 있으면 이미 기간으로 좁혀진 후보라 허용
        if (!results.isEmpty() || parsed.hasRange()) {
            appendResults(results, seenIds, weakTextResults, SearchType.TEXT,
                    memoSearchProperties.getTextWeakMaxResults(), maxTotal);
        }

        String message = results.isEmpty() ? "검색 결과가 없어요." : null;
        return MemoSearchResponse.of(results, message);
    }

    private void appendByCreatedAt(
            List<MemoSearchItemResponse> results,
            Set<Long> seenIds,
            List<Memo> textMemos,
            List<Memo> semanticMemos,
            boolean ascending,
            int totalLimit
    ) {
        record Candidate(Memo memo, SearchType type) {
        }

        Set<Long> pooledIds = new HashSet<>();
        List<Candidate> pool = new ArrayList<>();
        textMemos.stream().filter(memo -> pooledIds.add(memo.getId()))
                .forEach(memo -> pool.add(new Candidate(memo, SearchType.TEXT)));
        semanticMemos.stream().filter(memo -> pooledIds.add(memo.getId()))
                .forEach(memo -> pool.add(new Candidate(memo, SearchType.SEMANTIC)));

        Comparator<Candidate> byCreatedAt = Comparator
                .comparing((Candidate c) -> c.memo().getCreatedAt(), Comparator.nullsLast(Comparator.<LocalDateTime>naturalOrder()))
                .thenComparing(c -> c.memo().getId());
        pool.sort(ascending ? byCreatedAt : byCreatedAt.reversed());

        for (Candidate candidate : pool) {
            if (results.size() >= totalLimit) {
                break;
            }
            seenIds.add(candidate.memo().getId());
            results.add(MemoSearchItemResponse.from(candidate.memo(), candidate.type()));
        }
    }

    private void appendResults(
            List<MemoSearchItemResponse> results,
            Set<Long> seenIds,
            List<Memo> memos,
            SearchType searchType,
            int sectionLimit,
            int totalLimit
    ) {
        int added = 0;
        for (Memo memo : memos) {
            if (added >= sectionLimit || results.size() >= totalLimit) {
                break;
            }
            if (seenIds.add(memo.getId())) {
                results.add(MemoSearchItemResponse.from(memo, searchType));
                added++;
            }
        }
    }

    @Override
    public MemoRecentViewedResponse getRecentViewedMemos(Long userId) {
        // 검색 모달 [입력 완료 전] — 최근 열람한 메모를 최신 열람순으로 상위 N개 반환.
        int limit = memoSearchProperties.getRecentViewedLimit();
        List<Memo> memos = memoRepository.findRecentViewed(userId, limit);

        // 열람 이력이 하나도 없으면 검색 진입 화면이 비지 않도록 최근 생성 메모로 폴백한다.
        RecentViewedSource source = RecentViewedSource.RECENT_VIEWED;
        if (memos.isEmpty()) {
            source = RecentViewedSource.RECENT_CREATED;
            memos = memoRepository.findRecentCreated(userId, limit);
        }

        List<MemoRecentViewedResponse.Item> items = memos.stream()
                .map(MemoRecentViewedResponse.Item::from)
                .toList();

        return MemoRecentViewedResponse.of(source, items);
    }

    @Override
    public MemoRecommendationResponse recommendMemos(Long userId, MemoRecommendationRequest request) {
        // 선택한 메모가 모두 본인 소유이며 삭제되지 않았는지 검증 (남의 메모/없는 메모로 추천 요청 방지)
        List<Long> selectedMemoIds = request.memoIds();
        long ownedCount = memoRepository.countByIdInAndUserIdAndNotDeleted(userId, selectedMemoIds);
        if (ownedCount != selectedMemoIds.stream().distinct().count()) {
            throw unusableSelectedMemoException(userId, selectedMemoIds);
        }

        // Gate 1: 선택된 메모들 자체가 서로 응집돼 있지 않으면(평균 벡터가 대표성이 없으면) 후보 검색 없이 바로 종료
        Double cohesion = vectorStoreRepository.computeSelectionCohesion(userId, request.memoIds());
        if (cohesion != null && cohesion < memoRecommendationProperties.getCohesionThreshold()) {
            return MemoRecommendationResponse.empty("선택한 메모들끼리 연관성이 없어요.");
        }

        // Gate 2: 응집된 선택 기준으로 유사 후보 검색
        // 단일 선택은 평균화 효과가 없어 벡터 간 유사도가 구조적으로 낮게 나오므로 별도 임계값을 쓴다
        double candidateThreshold = request.memoIds().size() == 1
                ? memoRecommendationProperties.getSingleSelectionSimilarityThreshold()
                : memoRecommendationProperties.getCandidateSimilarityThreshold();
        List<Long> recommendedIds = vectorStoreRepository.findRecommendedMemoIds(userId, request.memoIds(), candidateThreshold);

        if (recommendedIds.isEmpty()) {
            return MemoRecommendationResponse.of(List.of());
        }

        List<Long> top3Ids = recommendedIds.stream().limit(3).toList();

        List<Memo> memos = memoRepository.findByIdInWithTagsAndNotDeleted(userId, top3Ids);

        Map<Long, Memo> memoById = memos.stream()
                .collect(Collectors.toMap(Memo::getId, Function.identity()));

        List<MemoRecommendationItemResponse> items = top3Ids.stream()
                .map(memoById::get)
                .filter(Objects::nonNull)
                .map(MemoRecommendationItemResponse::from)
                .toList();

        return MemoRecommendationResponse.of(items);
    }

    // == 휴지통 == //

    @Override
    public MemoTrashListResponse getTrashMemos(Long userId, LocalDateTime cursorDeletedAt, Long cursorMemoId, int size) {
        // 0 이하면 쿼리에서 예외, 너무 크면 휴지통 전체를 한 번에 조립하게 되므로 조회 전에 막는다
        if (size < 1 || size > memoTrashProperties.getMaxPageSize()) {
            throw new MemoException(MemoErrorCode.INVALID_PAGE_SIZE);
        }

        long totalCount = memoRepository.countTrashedMemos(userId);

        List<Memo> memos = memoRepository.findTrashedMemos(userId, cursorDeletedAt, cursorMemoId, size);
        if (memos.isEmpty()) {
            return MemoTrashListResponse.from(totalCount, List.of());
        }

        // 대표 이미지 s3Key + 개수만 프로젝션으로 조회 (대시보드와 동일)
        List<Long> memoIds = memos.stream().map(Memo::getId).toList();
        Map<Long, String> representativeImageS3KeyMap = memoImageRepository.findRepresentativeImageS3Keys(memoIds);
        Map<Long, Long> imageCountMap = memoImageRepository.countImagesByMemoId(memoIds);
        Map<Long, Long> fileCountMap = memoFileRepository.countFilesByMemoId(memoIds);

        LocalDateTime now = LocalDateTime.now();
        List<MemoTrashListResponse.TrashMemoResponse> responses = memos.stream()
                .map(memo -> {
                    String s3Key = representativeImageS3KeyMap.get(memo.getId());
                    return MemoTrashListResponse.TrashMemoResponse.of(
                            memo,
                            MarkdownUtil.strip(memo.getContent()),
                            s3Key != null ? s3Util.generatePresignedUrl(s3Key) : null,
                            imageCountMap.getOrDefault(memo.getId(), 0L).intValue(),
                            fileCountMap.getOrDefault(memo.getId(), 0L).intValue(),
                            memoTrashProperties.remainingDays(memo.getDeletedAt(), now)
                    );
                })
                .toList();

        return MemoTrashListResponse.from(totalCount, responses);
    }

    @Override
    public MemoDetailResponse getTrashMemoDetail(Long userId, Long memoId) {
        // 휴지통 미리보기는 열람 기록(lastViewedAt)을 남기지 않는다
        return toDetailResponse(getMyTrashedMemoOrThrow(memoId, userId));
    }

    @Override
    @Transactional
    public MemoResponse restoreMemo(Long userId, Long memoId) {
        Memo memo = getMyTrashedMemoOrThrow(memoId, userId);

        // 0이면 그 사이 다른 요청이 복원했거나 영구 삭제한 것
        if (memoRepository.restoreFromTrash(memoId) == 0) {
            throw new MemoException(MemoErrorCode.TRASH_MEMO_NOT_FOUND);
        }

        return MemoResponse.from(memo);
    }

    @Override
    @Transactional
    public void deleteTrashMemoPermanently(Long userId, Long memoId) {
        getMyTrashedMemoOrThrow(memoId, userId);

        if (purgeTrashedMemos(List.of(memoId), null) == 0) {
            throw new MemoException(MemoErrorCode.TRASH_MEMO_NOT_FOUND);
        }
    }

    @Override
    @Transactional
    public void emptyTrash(Long userId) {
        List<Long> memoIds = memoRepository.findTrashedIdsByUserId(userId);

        // IN 절이 너무 길어지지 않도록 배치 크기만큼 나눠서 지운다 (한 트랜잭션이라 중간 실패 시 전체 롤백)
        int chunkSize = memoTrashProperties.getPurgeBatchSize();
        for (int from = 0; from < memoIds.size(); from += chunkSize) {
            purgeTrashedMemos(memoIds.subList(from, Math.min(from + chunkSize, memoIds.size())), null);
        }
    }

    // 배치마다 트랜잭션을 따로 커밋해, 한 배치가 실패해도 앞서 지운 배치는 유지되게 한다
    @Override
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public int purgeExpiredTrash(LocalDateTime cutoff, int batchSize) {
        int totalPurged = 0;
        long lastCheckedId = 0;

        // 삭제 건수가 아니라 "어디까지 확인했는지(ID)"로 진행한다.
        // 한 배치가 그 사이 모두 복원돼 0건이어도 뒤의 만료 메모를 계속 처리하고, 같은 ID를 다시 보지 않는다.
        while (true) {
            List<Long> memoIds = memoRepository.findExpiredTrashedIds(cutoff, lastCheckedId, PageRequest.of(0, batchSize));
            if (memoIds.isEmpty()) {
                break;
            }

            Integer purged = transactionTemplate.execute(status -> purgeTrashedMemos(memoIds, cutoff));
            totalPurged += purged == null ? 0 : purged;
            lastCheckedId = memoIds.get(memoIds.size() - 1);

            if (memoIds.size() < batchSize) {
                break;
            }
        }

        return totalPurged;
    }

    // 휴지통 메모 영구 삭제. 호출하는 쪽 트랜잭션 안에서 실행돼야 한다.
    // 대상 행 잠금 → S3 키 수집 → 태그/첨부/벡터/메모 행 삭제 → 커밋 후 S3 정리(이벤트)
    // expiredBefore: 자동 삭제면 보존 기간 기준 시각(잠글 때 다시 확인), 사용자 요청이면 null
    // 반환값 = 실제로 삭제한 메모 수
    private int purgeTrashedMemos(List<Long> memoIds, LocalDateTime expiredBefore) {
        if (memoIds.isEmpty()) {
            return 0;
        }

        // 복원과 동시에 실행돼도 휴지통에 남아 있는 메모만 지우도록 잠금으로 대상을 확정한다.
        // 자동 삭제는 조회 이후 복원했다가 다시 휴지통에 넣은 메모(새 보존 기간)를 지우지 않도록 기준 시각도 다시 본다.
        List<Long> targetIds = expiredBefore == null
                ? memoRepository.lockTrashedIds(memoIds)
                : memoRepository.lockExpiredTrashedIds(memoIds, expiredBefore);
        if (targetIds.isEmpty()) {
            return 0;
        }

        Map<Long, List<String>> imageKeysByMemoId = memoImageRepository.findByMemoIdIn(targetIds).stream()
                .collect(Collectors.groupingBy(image -> image.getMemo().getId(),
                        Collectors.mapping(MemoImage::getImageS3Key, Collectors.toList())));
        Map<Long, List<String>> fileKeysByMemoId = memoFileRepository.findByMemoIdIn(targetIds).stream()
                .collect(Collectors.groupingBy(file -> file.getMemo().getId(),
                        Collectors.mapping(MemoFile::getFileS3Key, Collectors.toList())));

        // FK 순서대로 자식 → 메모. 벡터는 같은 DB라 이 트랜잭션에서 함께 지운다
        // (커밋 후 따로 지우면 실패 시 메모가 이미 없어 다시 지울 방법이 없다)
        memoTagRepository.deleteByMemoIdIn(targetIds);
        memoImageRepository.deleteByMemoIdIn(targetIds);
        memoFileRepository.deleteByMemoIdIn(targetIds);
        vectorStoreRepository.deleteByMemoIds(targetIds);
        int deleted = memoRepository.deleteTrashedByIdIn(targetIds);

        List<MemoPurgedEvent.PurgedMemo> purgedMemos = targetIds.stream()
                .map(id -> new MemoPurgedEvent.PurgedMemo(
                        id,
                        imageKeysByMemoId.getOrDefault(id, List.of()),
                        fileKeysByMemoId.getOrDefault(id, List.of())
                ))
                .toList();
        eventPublisher.publishEvent(new MemoPurgedEvent(purgedMemos));

        return deleted;
    }

    private Memo getMyTrashedMemoOrThrow(Long memoId, Long userId) {
        Memo memo = memoRepository.findTrashedById(memoId)
                .orElseThrow(() -> new MemoException(MemoErrorCode.TRASH_MEMO_NOT_FOUND));
        checkMyMemo(memo, userId);
        return memo;
    }

    // == 내부 헬퍼 메서드들== //

    // 메모 검증
    private void checkMyMemo(Memo memo, Long userId) {
        if (!memo.getUser().getId().equals(userId)) {
            throw new MemoException(MemoErrorCode.FORBIDDEN_MEMO);
        }
    }

    // User 찾기
    private User getUserOrThrow(Long userId) {
        return userRepository.findById(userId)
                .orElseThrow(() -> new UserException(UserErrorCode.NOT_FOUND_USER));
    }

    // Memo 찾기
    private Memo getMemoOrThrow(Long memoId) {
        return memoRepository.findByIdAndNotDeleted(memoId)
                .orElseThrow(() -> new MemoException(MemoErrorCode.MEMO_NOT_FOUND));
    }

    // 요청으로 온 태그 최종 상태를 메모에 반영한다 (유지=우선순위만 갱신, 추가=신규 생성, 빠진 것=삭제)
    private void syncTags(Memo memo, List<String> tagNames, User user) {
        List<String> desired = (tagNames == null)
                ? List.of()
                : tagNames.stream().distinct().toList();

        if (desired.isEmpty()) {
            memo.getMemoTags().clear();
            return;
        }

        Map<String, Tag> tagsByName = findOrCreateTags(desired, user);

        // 삭제 = 현재 - 최종. 유지되는 행은 건드리지 않는다.
        Set<String> desiredNames = Set.copyOf(desired);
        memo.getMemoTags().removeIf(memoTag -> !desiredNames.contains(memoTag.getTag().getName()));

        Map<String, MemoTag> keptByName = memo.getMemoTags().stream()
                .collect(Collectors.toMap(memoTag -> memoTag.getTag().getName(), Function.identity()));

        for (int priority = 0; priority < desired.size(); priority++) {
            String name = desired.get(priority);
            MemoTag kept = keptByName.get(name);

            if (kept != null) {
                kept.updatePriority(priority);
            } else {
                memo.addTag(tagsByName.get(name), priority);
            }
        }

        // @OrderBy는 DB에서 로드할 때만 적용되므로, 같은 트랜잭션에서도 최종 순서가 보이도록 맞춘다.
        memo.getMemoTags().sort(Comparator.comparing(MemoTag::getTagPriority));
    }

    // 태그 처리 (중복 제거 + 우선순위) — syncTags로 대체됨
//    private void attachTags(Memo memo, List<String> tagNames, User user) {
//        if (tagNames == null || tagNames.isEmpty()) {
//            return;
//        }
//
//        List<String> uniqueTagNames = tagNames.stream()
//                .distinct()
//                .toList();
//
//        Map<String, Tag> tagsByName = findOrCreateTags(uniqueTagNames, user);
//
//        for (int priority = 0; priority < uniqueTagNames.size(); priority++) {
//            String tagName = uniqueTagNames.get(priority);
//            memo.addTag(tagsByName.get(tagName), priority);
//        }
//    }

    private Map<String, Tag> findOrCreateTags(List<String> tagNames, User user) {
        List<Tag> existingTags = tagRepository.findAllByNameInAndUser(tagNames, user);
        Map<String, Tag> tagsByName = new HashMap<>(existingTags.stream()
                .collect(Collectors.toMap(Tag::getName, Function.identity())));

        List<Tag> newTags = tagNames.stream()
                .filter(name -> !tagsByName.containsKey(name))
                .map(name -> Tag.create(name, user))
                .toList();

        if (!newTags.isEmpty()) {
            tagRepository.saveAll(newTags);
            newTags.forEach(tag -> tagsByName.put(tag.getName(), tag));
        }

        return tagsByName;
    }

    // 선택한 메모 중 쓸 수 없는 게 있을 때, 휴지통 메모가 섞였으면 409로 따로 알린다(없거나 남의 메모면 404)
    private MemoException unusableSelectedMemoException(Long userId, List<Long> memoIds) {
        return memoRepository.countTrashedByIdInAndUserId(userId, memoIds) > 0
                ? new MemoException(MemoErrorCode.SOURCE_MEMO_IN_TRASH)
                : new MemoException(MemoErrorCode.SOURCE_MEMO_NOT_FOUND);
    }

    private void validateSourceMemos(Long userId, List<Long> sourceMemoIds, List<Memo> sourceMemos) {
        Set<Long> requestedIds = Set.copyOf(sourceMemoIds);
        Set<Long> foundIds = sourceMemos.stream()
                .map(Memo::getId)
                .collect(Collectors.toSet());

        if (requestedIds.size() != foundIds.size()) {
            throw unusableSelectedMemoException(userId, sourceMemoIds);
        }
    }

    private List<String> resolveCommonTagNames(List<Memo> sourceMemos) {
        String commonTag = null;

        for (Memo memo : sourceMemos) {
            List<Tag> tags = memo.getTags();
            if (tags.size() != 1) {
                return List.of();
            }

            String tagName = tags.get(0).getName();
            if (commonTag == null) {
                commonTag = tagName;
                continue;
            }

            if (!commonTag.equals(tagName)) {
                return List.of();
            }
        }

        if (commonTag == null) {
            return List.of();
        }

        return List.of(commonTag);
    }

    private void saveMemoImages(
            Memo memo,
            List<MemoCreateRequest.ImageRequest> images,
            Long userId,
            Map<String, Long> actualBytesByKey
    ) {
        if (images == null || images.isEmpty()) {
            return;
        }

        List<MemoImage> memoImages = images.stream()
                .map(r -> createMemoImage(memo, r, userId, actualBytesByKey.get(r.s3Key())))
                .toList();

        memoImageRepository.saveAll(memoImages);

        eventPublisher.publishEvent(
                new MemoImageCreatedEvent(
                        memo.getId(),
                        userId,
                        memoImages.stream()
                                .map(MemoImage::getId)
                                .toList()
                )
        );
    }

    private MemoImage createMemoImage(
            Memo memo,
            MemoCreateRequest.ImageRequest request,
            Long userId,
            Long actualBytes
    ) {
        return MemoImage.builder()
                .memo(memo)
                .imageS3Key(request.s3Key())
                .imageName(request.imageName())
                .imageBytes(actualBytes)
                .imageExtension(s3KeyUtil.extractExtension(request.s3Key()))
                .imagePriority(request.priority())
                .build();
    }

    private void saveMemoFiles(
            Memo memo,
            List<MemoCreateRequest.FileRequest> files,
            Long userId,
            Map<String, Long> actualBytesByKey
    ) {
        if (files == null || files.isEmpty()) {
            return;
        }

        List<MemoFile> memoFiles = files.stream()
                .map(r -> createMemoFile(memo, r, userId, actualBytesByKey.get(r.s3Key())))
                .toList();

        memoFileRepository.saveAll(memoFiles);

        eventPublisher.publishEvent(
                new MemoFileCreatedEvent(
                        memo.getId(),
                        userId,
                        memoFiles.stream()
                                .map(MemoFile::getId)
                                .toList()
                )
        );
    }

    private MemoFile createMemoFile(
            Memo memo,
            MemoCreateRequest.FileRequest request,
            Long userId,
            Long actualBytes
    ) {
        return MemoFile.builder()
                .memo(memo)
                .fileS3Key(request.s3Key())
                .fileName(request.fileName())
                .fileBytes(actualBytes)
                .fileExtension(s3KeyUtil.extractExtension(request.s3Key()))
                .filePriority(request.priority())
                .build();
    }


    private MemoListDashboardResponse.MemoDashboardResponse mapToDashboardResponse(
            Memo memo,
            Map<Long, String> representativeImageS3KeyMap,
            Map<Long, Long> imageCountMap,
            Map<Long, Long> fileCountMap
    ) {
        String s3Key = representativeImageS3KeyMap.get(memo.getId());
        String representativeImageUrl = (s3Key != null) ? s3Util.generatePresignedUrl(s3Key) : null;

        return MemoListDashboardResponse.MemoDashboardResponse.of(
                memo,
                MarkdownUtil.strip(memo.getContent()),
                representativeImageUrl,
                imageCountMap.getOrDefault(memo.getId(), 0L).intValue(),
                fileCountMap.getOrDefault(memo.getId(), 0L).intValue()
        );
    }

    private List<MemoDetailResponse.ImageInfo> mapToImageInfos(List<MemoImage> memoImages) {
        return memoImages.stream()
                .map(image -> new MemoDetailResponse.ImageInfo(
                        image.getId(),
                        s3Util.generatePresignedUrl(image.getImageS3Key()),
                        image.getImageName(),
                        image.getImageExtension(),
                        FileSizeUtil.format(image.getImageBytes())
                ))
                .filter(img -> img.imageUrl() != null)
                .toList();
    }

    private List<MemoDetailResponse.FileInfo> mapToFileInfos(List<MemoFile> memoFiles) {
        return memoFiles.stream()
                .map(file -> new MemoDetailResponse.FileInfo(
                        file.getId(),
                        s3Util.generatePresignedUrl(file.getFileS3Key()),
                        file.getFileName(),
                        file.getFileExtension(),
                        FileSizeUtil.format(file.getFileBytes())
                ))
                .filter(f -> f.fileUrl() != null)
                .toList();
    }

    private void validateImageCount(List<?> images) {
        if (images != null && images.size() > MAX_IMAGE_COUNT) {
            throw new MemoException(MemoErrorCode.TOO_MANY_IMAGES);
        }
    }

    private void validateFileCount(List<?> files) {
        if (files != null && files.size() > MAX_FILE_COUNT) {
            throw new MemoException(MemoErrorCode.TOO_MANY_FILES);
        }
    }

    private Map<String, Long> validateUploadedMedia(Long userId, MemoCreateRequest request) {
        return validateUploadedMedia(
                userId,
                extractS3Keys(request.images(), MemoCreateRequest.ImageRequest::s3Key),
                extractS3Keys(request.files(), MemoCreateRequest.FileRequest::s3Key)
        );
    }

    private boolean isBlank(String value) {
        return value == null || value.isBlank();
    }

    /**
     * 요청만으로 판단 가능한 이미지 수정 항목 검증. DB·S3 접근이 없어 트랜잭션 밖에서 수행한다.
     * 각 항목은 유지(imageId) 또는 추가(s3Key) 중 "정확히 하나"만 가져야 한다.
     */
    private void validateImageEditShape(List<MemoUpdateRequest.ImageEdit> edits) {
        for (MemoUpdateRequest.ImageEdit e : edits) {
            if ((e.imageId() == null) == (e.s3Key() == null)) {
                throw new MemoException(MemoErrorCode.INVALID_ATTACHMENT_EDIT);
            }
            // 신규 추가분은 파일명이 필수(확장자는 s3Key에서 뽑는다). 유지분은 서버가 이미 보관하므로 요구하지 않는다.
            if (e.s3Key() != null && isBlank(e.imageName())) {
                throw new MemoException(MemoErrorCode.MISSING_ATTACHMENT_METADATA);
            }
        }
        // 최종 개수 = 유지 + 추가 = 요청 항목 수
        if (edits.size() > MAX_IMAGE_COUNT) {
            throw new MemoException(MemoErrorCode.TOO_MANY_IMAGES);
        }
    }

    private void validateFileEditShape(List<MemoUpdateRequest.FileEdit> edits) {
        for (MemoUpdateRequest.FileEdit e : edits) {
            if ((e.fileId() == null) == (e.s3Key() == null)) {
                throw new MemoException(MemoErrorCode.INVALID_ATTACHMENT_EDIT);
            }
            if (e.s3Key() != null && isBlank(e.fileName())) {
                throw new MemoException(MemoErrorCode.MISSING_ATTACHMENT_METADATA);
            }
        }
        if (edits.size() > MAX_FILE_COUNT) {
            throw new MemoException(MemoErrorCode.TOO_MANY_FILES);
        }
    }

    // 신규 추가분(기존 id가 없는 항목)의 s3Key만 모은다.
    private <T> List<String> newAttachmentKeys(
            List<T> edits,
            Function<T, Long> idExtractor,
            Function<T, String> keyExtractor
    ) {
        if (edits == null) {
            return List.of();
        }
        return edits.stream()
                .filter(e -> idExtractor.apply(e) == null)
                .map(keyExtractor)
                .toList();
    }

    private <T> List<String> extractS3Keys(List<T> items, Function<T, String> keyExtractor) {
        if (items == null) {
            return List.of();
        }
        return items.stream().map(keyExtractor).toList();
    }

    /**
     * 신규 업로드된 첨부의 s3Key(소유자·용도별 prefix)와 S3 실제 객체 크기를 검증한다.
     * 메모 생성/수정 양쪽에서 공용으로 쓰며, 반환값은 s3Key → 실제 바이트 수.
     */
    private Map<String, Long> validateUploadedMedia(
            Long userId,
            List<String> imageS3Keys,
            List<String> fileS3Keys
    ) {
        List<CompletableFuture<UploadedMedia>> validations = new ArrayList<>();

        imageS3Keys.forEach(s3Key -> validations.add(CompletableFuture.supplyAsync(
                () -> validateUploadedMedia(userId, "memo-image", s3Key, MAX_IMAGE_BYTES, MemoErrorCode.IMAGE_TOO_LARGE),
                ioExecutor
        )));
        fileS3Keys.forEach(s3Key -> validations.add(CompletableFuture.supplyAsync(
                () -> validateUploadedMedia(userId, "memo-file", s3Key, MAX_FILE_BYTES, MemoErrorCode.FILE_TOO_LARGE),
                ioExecutor
        )));

        try {
            return validations.stream()
                    .map(CompletableFuture::join)
                    .collect(Collectors.toMap(UploadedMedia::s3Key, UploadedMedia::bytes, (first, ignored) -> first));
        } catch (CompletionException e) {
            if (e.getCause() instanceof RuntimeException runtimeException) {
                throw runtimeException;
            }
            throw e;
        }
    }

    private UploadedMedia validateUploadedMedia(
            Long userId,
            String prefix,
            String s3Key,
            long maxBytes,
            MemoErrorCode errorCode
    ) {
        s3KeyUtil.validateS3Key(userId, prefix, s3Key);
        long actualBytes = s3Util.getObjectMetadata(s3Key).contentLength();
        if (actualBytes > maxBytes) {
            throw new MemoException(errorCode);
        }
        return new UploadedMedia(s3Key, actualBytes);
    }

    private record UploadedMedia(String s3Key, long bytes) {
    }

    // presigned URL 발급 시점의 확장자 검증. 여기서 통과한 값만 s3Key에 들어간다.
    private void validateExtensions(
            List<MemoPresignedUrlRequest.UploadRequest> items,
            Set<String> allowed
    ) {
        if (items == null || items.isEmpty()) {
            return;
        }

        boolean anyUnsupported = items.stream()
                .map(MemoPresignedUrlRequest.UploadRequest::extension)
                .anyMatch(extension -> extension == null
                        || !allowed.contains(extension.toLowerCase(Locale.ROOT)));

        if (anyUnsupported) {
            throw new MemoException(MemoErrorCode.UNSUPPORTED_EXTENSION);
        }
    }

    private <T> void validateBytes(
            List<T> items,
            Function<T, Long> sizeExtractor,
            long maxBytes,
            MemoErrorCode errorCode
    ) {
        if (items == null || items.isEmpty()) {
            return;
        }

        boolean anyTooLarge = items.stream()
                .map(sizeExtractor)
                .anyMatch(size -> size != null && size > maxBytes);

        if (anyTooLarge) {
            throw new MemoException(errorCode);
        }
    }

    private List<Long> parseSourceIds(String source) {
        if (source == null || source.isBlank()) {
            return Collections.emptyList();
        }

        String normalized = source.trim();
        if (normalized.startsWith("[") && normalized.endsWith("]")) {
            normalized = normalized.substring(1, normalized.length() - 1);
        }

        if (normalized.isBlank()) {
            return Collections.emptyList();
        }

        try {
            return Arrays.stream(normalized.split(","))
                    .map(String::trim)
                    .map(Long::parseLong)
                    .toList();
        } catch (NumberFormatException e) {
            return Collections.emptyList();
        }
    }
}
