package com.noticecatch.api.domain.notice.service;

import com.noticecatch.api.domain.notice.dto.response.NoticeDetailResponse.AiSummaryDto;
import com.noticecatch.api.domain.notice.entity.Notice;
import com.noticecatch.api.domain.notice.repository.NoticeRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.PageRequest;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

// 크롤러가 DB에 직접 insert하는 신규 공지 중 AI 요약이 아직 없는 건을 30초마다 스캔해 Gemini 요약을 생성·저장한다.
// 주기(30초)당 처리 건수(BATCH_SIZE)를 곱한 값이 분당 15회를 넘지 않게 제한한다.
// 이 메서드 자체는 트랜잭션 없이 실행된다 — Gemini 호출(블로킹 네트워크)이 끝난 뒤
// 공지 1건의 저장만 NoticeSummaryPersistenceService가 REQUIRES_NEW로 커밋하므로,
// DB 커넥션이 네트워크 호출 시간만큼 잡혀있지 않고, 한 건의 저장 실패가 다른 건에 전파되지도 않는다.
@Slf4j
@Service
@RequiredArgsConstructor
public class NoticeSummaryBatchService {

    private static final int BATCH_SIZE = 5;
    // 실패가 반복되는 공지를 건너뛸 수 있도록 한 번에 넉넉히 후보를 읽어 온다
    private static final int CANDIDATE_WINDOW = BATCH_SIZE * 10;
    private static final Duration BASE_BACKOFF = Duration.ofMinutes(1);
    private static final Duration MAX_BACKOFF = Duration.ofHours(6);

    private final NoticeRepository noticeRepository;
    private final GeminiSummaryService geminiSummaryService;
    private final NoticeSummaryPersistenceService noticeSummaryPersistenceService;

    // 공지 id → 실패 횟수·다음 재시도 가능 시각 (서버 재시작 시 초기화 — 그때 한 번씩 다시 시도해도 무방)
    private final Map<Long, Failure> failures = new ConcurrentHashMap<>();
    private Clock clock = Clock.systemDefaultZone();

    private record Failure(int count, Instant retryAfter) {
    }

    // 오래된 순으로 BATCH_SIZE건만 가져오면, Gemini가 계속 거절하는 공지(본문 과다·안전 필터 등)가
    // 앞에 5건 쌓였을 때 매 주기 같은 5건만 재시도하고 새 공지는 영영 요약되지 않는다.
    // 실패한 공지는 1분 → 2분 → 4분 … 최대 6시간까지 뒤로 미루고, 그 사이 다른 공지를 처리한다.
    @Scheduled(fixedDelay = 30 * 1000)
    public void summarizePendingNotices() {
        Instant now = clock.instant();
        List<Notice> candidates = noticeRepository.findByNoticeSummaryIsNull(PageRequest.of(0, CANDIDATE_WINDOW));
        List<Notice> pendingNotices = new ArrayList<>();
        for (Notice notice : candidates) {
            Failure failure = failures.get(notice.getId());
            if (failure == null || !now.isBefore(failure.retryAfter())) {
                pendingNotices.add(notice);
                if (pendingNotices.size() == BATCH_SIZE) {
                    break;
                }
            }
        }

        for (Notice notice : pendingNotices) {
            try {
                AiSummaryDto summary = geminiSummaryService.generateSummary(notice.getTitle(), notice.getContent());
                noticeSummaryPersistenceService.saveSummary(notice.getId(), summary);
                failures.remove(notice.getId());
                log.info("공지(id={}) AI 요약 생성 성공", notice.getId());
            } catch (Exception e) {
                Failure next = recordFailure(notice.getId(), now);
                // 실패한 공지는 noticeSummary가 여전히 null이므로 대기 시간이 지나면 다시 시도된다
                log.warn("공지(id={}) AI 요약 생성 실패 {}회째, {} 이후 재시도: {}",
                        notice.getId(), next.count(), next.retryAfter(), e.getMessage());
            }
        }
    }

    private Failure recordFailure(Long noticeId, Instant now) {
        return failures.compute(noticeId, (id, prev) -> {
            int count = prev == null ? 1 : prev.count() + 1;
            long factor = 1L << Math.min(count - 1, 20);
            Duration backoff = BASE_BACKOFF.multipliedBy(factor);
            if (backoff.compareTo(MAX_BACKOFF) > 0) {
                backoff = MAX_BACKOFF;
            }
            return new Failure(count, now.plus(backoff));
        });
    }

    void setClock(Clock clock) {
        this.clock = clock;
    }
}
