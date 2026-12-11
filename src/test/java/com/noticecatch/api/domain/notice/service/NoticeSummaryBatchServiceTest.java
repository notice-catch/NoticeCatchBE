package com.noticecatch.api.domain.notice.service;

import com.noticecatch.api.domain.notice.dto.response.NoticeDetailResponse.AiSummaryDto;
import com.noticecatch.api.domain.notice.entity.Notice;
import com.noticecatch.api.domain.notice.repository.NoticeRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.domain.PageRequest;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

@ExtendWith(MockitoExtension.class)
class NoticeSummaryBatchServiceTest {

    @Mock
    private NoticeRepository noticeRepository;
    @Mock
    private GeminiSummaryService geminiSummaryService;
    @Mock
    private NoticeSummaryPersistenceService noticeSummaryPersistenceService;

    private NoticeSummaryBatchService noticeSummaryBatchService;

    @BeforeEach
    void setUp() {
        noticeSummaryBatchService = new NoticeSummaryBatchService(
                noticeRepository, geminiSummaryService, noticeSummaryPersistenceService);
    }

    private Notice notice(Long id, String title, String content) {
        return Notice.builder().id(id).title(title).content(content).build();
    }

    private AiSummaryDto summary() {
        return AiSummaryDto.builder()
                .eligibility("직전 학기 12학점 이상 이수자")
                .benefit("등록금 전액 면제")
                .deadline("2026년 7월 9일까지")
                .build();
    }

    @Test
    void 요약이_없는_공지가_없으면_Gemini를_호출하지_않는다() {
        given(noticeRepository.findByNoticeSummaryIsNull(any(PageRequest.class))).willReturn(List.of());

        noticeSummaryBatchService.summarizePendingNotices();

        verify(geminiSummaryService, never()).generateSummary(any(), any());
        verify(noticeSummaryPersistenceService, never()).saveSummary(any(), any());
    }

    @Test
    void 요약_생성에_성공하면_건별_저장을_별도_트랜잭션에_위임한다() {
        Notice notice = notice(1L, "장학금 안내", "본문 내용");
        AiSummaryDto summary = summary();
        given(noticeRepository.findByNoticeSummaryIsNull(any(PageRequest.class))).willReturn(List.of(notice));
        given(geminiSummaryService.generateSummary("장학금 안내", "본문 내용")).willReturn(summary);

        noticeSummaryBatchService.summarizePendingNotices();

        verify(noticeSummaryPersistenceService).saveSummary(1L, summary);
    }

    @Test
    void Gemini_호출이_실패한_공지는_저장을_시도하지_않고_나머지는_정상_처리된다() {
        Notice failing = notice(1L, "실패 공지", "본문1");
        Notice succeeding = notice(2L, "성공 공지", "본문2");
        AiSummaryDto succeedingSummary = summary();
        given(noticeRepository.findByNoticeSummaryIsNull(any(PageRequest.class)))
                .willReturn(List.of(failing, succeeding));
        given(geminiSummaryService.generateSummary("실패 공지", "본문1"))
                .willThrow(new RuntimeException("Gemini 호출 실패", new RuntimeException("timeout")));
        given(geminiSummaryService.generateSummary("성공 공지", "본문2")).willReturn(succeedingSummary);

        assertThatCode(() -> noticeSummaryBatchService.summarizePendingNotices()).doesNotThrowAnyException();

        verify(noticeSummaryPersistenceService, never()).saveSummary(eq(1L), any());
        verify(noticeSummaryPersistenceService).saveSummary(2L, succeedingSummary);
    }

    @Test
    void 한_건의_저장_실패가_같은_배치의_다른_건_처리를_막지_않는다() {
        Notice failing = notice(1L, "저장 실패 공지", "본문1");
        Notice succeeding = notice(2L, "저장 성공 공지", "본문2");
        AiSummaryDto failingSummary = summary();
        AiSummaryDto succeedingSummary = summary();
        given(noticeRepository.findByNoticeSummaryIsNull(any(PageRequest.class)))
                .willReturn(List.of(failing, succeeding));
        given(geminiSummaryService.generateSummary("저장 실패 공지", "본문1")).willReturn(failingSummary);
        given(geminiSummaryService.generateSummary("저장 성공 공지", "본문2")).willReturn(succeedingSummary);
        doThrow(new RuntimeException("DB 저장 실패")).when(noticeSummaryPersistenceService).saveSummary(1L, failingSummary);

        assertThatCode(() -> noticeSummaryBatchService.summarizePendingNotices()).doesNotThrowAnyException();

        verify(noticeSummaryPersistenceService).saveSummary(2L, succeedingSummary);
    }

    @Test
    void 계속_실패하는_공지가_앞에_쌓여도_다음_주기에는_새_공지를_요약한다() {
        Instant t0 = Instant.parse("2026-12-11T00:00:00Z");
        noticeSummaryBatchService.setClock(Clock.fixed(t0, ZoneId.of("UTC")));
        List<Notice> candidates = new ArrayList<>();
        for (long id = 1; id <= 5; id++) {
            candidates.add(notice(id, "거절 공지" + id, "본문"));
        }
        Notice fresh = notice(6L, "새 공지", "본문6");
        candidates.add(fresh);
        AiSummaryDto summary = summary();
        given(noticeRepository.findByNoticeSummaryIsNull(any(PageRequest.class))).willReturn(candidates);
        for (long id = 1; id <= 5; id++) {
            given(geminiSummaryService.generateSummary("거절 공지" + id, "본문")).willThrow(new RuntimeException("안전 필터"));
        }
        given(geminiSummaryService.generateSummary("새 공지", "본문6")).willReturn(summary);

        // 1주기: 오래된 5건을 시도해 모두 실패
        noticeSummaryBatchService.summarizePendingNotices();
        verify(noticeSummaryPersistenceService, never()).saveSummary(eq(6L), any());

        // 2주기(30초 뒤): 실패한 5건은 대기 중이므로 건너뛰고 새 공지를 처리
        noticeSummaryBatchService.setClock(Clock.fixed(t0.plusSeconds(30), ZoneId.of("UTC")));
        noticeSummaryBatchService.summarizePendingNotices();
        verify(noticeSummaryPersistenceService).saveSummary(6L, summary);
        verify(geminiSummaryService, times(1)).generateSummary("거절 공지1", "본문");
    }

    @Test
    void 대기_시간이_지나면_실패했던_공지를_다시_시도한다() {
        Instant t0 = Instant.parse("2026-12-11T00:00:00Z");
        noticeSummaryBatchService.setClock(Clock.fixed(t0, ZoneId.of("UTC")));
        Notice flaky = notice(1L, "일시 실패 공지", "본문");
        AiSummaryDto summary = summary();
        given(noticeRepository.findByNoticeSummaryIsNull(any(PageRequest.class))).willReturn(List.of(flaky));
        given(geminiSummaryService.generateSummary("일시 실패 공지", "본문"))
                .willThrow(new RuntimeException("timeout"))
                .willReturn(summary);

        noticeSummaryBatchService.summarizePendingNotices();                       // 실패 → 1분 대기
        noticeSummaryBatchService.setClock(Clock.fixed(t0.plusSeconds(30), ZoneId.of("UTC")));
        noticeSummaryBatchService.summarizePendingNotices();                       // 대기 중 → 건너뜀
        verify(geminiSummaryService, times(1)).generateSummary("일시 실패 공지", "본문");

        noticeSummaryBatchService.setClock(Clock.fixed(t0.plus(Duration.ofMinutes(1)), ZoneId.of("UTC")));
        noticeSummaryBatchService.summarizePendingNotices();                       // 대기 끝 → 재시도 성공
        verify(noticeSummaryPersistenceService).saveSummary(1L, summary);
    }
}
