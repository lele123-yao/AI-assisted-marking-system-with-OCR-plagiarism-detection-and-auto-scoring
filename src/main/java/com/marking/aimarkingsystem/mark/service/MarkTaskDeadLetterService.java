package com.marking.aimarkingsystem.mark.service;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.marking.aimarkingsystem.common.exception.BusinessException;
import com.marking.aimarkingsystem.mark.entity.MarkTask;
import com.marking.aimarkingsystem.mark.entity.MarkTaskDeadLetter;
import com.marking.aimarkingsystem.mark.mapper.MarkTaskDeadLetterMapper;
import com.marking.aimarkingsystem.mark.mapper.MarkTaskMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * 死信留存与补偿服务。
 *
 * 解决原设计的问题：DeadLetterConsumer 只打日志 + ack，消息从 DLQ 删除后只剩
 * mark_task.status=4 一行状态，既没有告警，也无法批量重投。
 *
 * 现在的链路：
 * 1. 死信消费者收到消息 → 调用 {@link #record} 把消息体、失败原因、重试快照落表；
 * 2. 定时任务 {@link #scan} 扫这张表：
 *    - 任务已成功/已删除 → 自动结案（status=2）；
 *    - 待处理且超过冷却期 → 调 MarkTaskRecoveryService.retryForSystem 重新投递；
 *    - 自动重投达到上限 → 转人工（status=3）；
 *    - 超过告警阈值未处理 → 打告警日志（每小时对同一批不重复刷屏）；
 * 3. 运维可通过接口查看死信、手动单条重投或批量重投。
 *
 * 为什么扫表而不是扫 DLQ：RabbitMQ 不支持按内容扫描队列，且 DLQ 消息必须被 ack
 * 才能避免堆积；把"可检索、可告警、可重投"的职责放到数据库，是更可控的做法。
 */
@Service
public class MarkTaskDeadLetterService {

    private static final Logger log = LoggerFactory.getLogger(MarkTaskDeadLetterService.class);

    /** 待自动处理 */
    public static final int STATUS_PENDING = 0;
    /** 已重投，等待消费结果 */
    public static final int STATUS_RETRIED = 1;
    /** 已解决或已忽略 */
    public static final int STATUS_RESOLVED = 2;
    /** 自动重投次数用尽，转人工 */
    public static final int STATUS_NEED_MANUAL = 3;

    private static final int MAX_MESSAGE_BODY = 4000;
    private static final int MAX_ERROR_MSG = 900;
    private static final int RESOLVE_BATCH_SIZE = 50;
    private static final int ALERT_BATCH_SIZE = 100;

    private final MarkTaskDeadLetterMapper deadLetterMapper;
    private final MarkTaskMapper markTaskMapper;
    private final MarkTaskRecoveryService recoveryService;

    @Value("${mark.dead-letter.enabled:true}")
    private boolean enabled;

    /** 死信自动重投上限（与 mark_task 的 3 次重试相互独立） */
    @Value("${mark.dead-letter.max-retry-times:2}")
    private int maxRetryTimes;

    /** 同一任务两次自动重投之间的冷却时间 */
    @Value("${mark.dead-letter.retry-backoff-minutes:10}")
    private long retryBackoffMinutes;

    /** 超过该时长仍未处理则告警 */
    @Value("${mark.dead-letter.alert-threshold-minutes:30}")
    private long alertThresholdMinutes;

    @Value("${mark.dead-letter.scan-batch-size:20}")
    private int scanBatchSize;

    public MarkTaskDeadLetterService(MarkTaskDeadLetterMapper deadLetterMapper,
                                     MarkTaskMapper markTaskMapper,
                                     MarkTaskRecoveryService recoveryService) {
        this.deadLetterMapper = deadLetterMapper;
        this.markTaskMapper = markTaskMapper;
        this.recoveryService = recoveryService;
    }

    // ==================== 落库 ====================

    /**
     * 死信消息落库（由 DeadLetterConsumer 调用）。
     *
     * 同一任务只保留一条记录：重复进死信时累加 eventCount、刷新消息体与失败原因，
     * 并把状态重置回待处理，交给定时任务重新评估。
     */
    public void record(String taskNo, MarkTask task, String messageBody) {
        String safeTaskNo = StringUtils.hasText(taskNo)
                ? taskNo
                : "UNKNOWN-" + UUID.randomUUID().toString().replace("-", "");
        String safeBody = truncate(messageBody, MAX_MESSAGE_BODY);

        MarkTaskDeadLetter existing = findByTaskNo(safeTaskNo);
        if (existing != null) {
            applyLatest(existing, task, safeBody);
            existing.setStatus(STATUS_PENDING);
            existing.setEventCount(nvl(existing.getEventCount()) + 1);
            deadLetterMapper.updateById(existing);
            log.warn("死信任务已更新留存记录: taskNo={}, eventCount={}",
                    safeTaskNo, existing.getEventCount());
            return;
        }

        MarkTaskDeadLetter record = new MarkTaskDeadLetter();
        record.setTaskNo(safeTaskNo);
        applyLatest(record, task, safeBody);
        record.setRetryTimes(0);
        record.setStatus(STATUS_PENDING);
        record.setEventCount(1);
        try {
            deadLetterMapper.insert(record);
            log.warn("死信任务已落库: taskNo={}, taskId={}", safeTaskNo, record.getTaskId());
        } catch (DuplicateKeyException e) {
            // 多实例同时消费同一任务：唯一键兜底，退化为更新
            MarkTaskDeadLetter current = findByTaskNo(safeTaskNo);
            if (current != null) {
                applyLatest(current, task, safeBody);
                current.setStatus(STATUS_PENDING);
                current.setEventCount(nvl(current.getEventCount()) + 1);
                deadLetterMapper.updateById(current);
            }
        }
    }

    private void applyLatest(MarkTaskDeadLetter record, MarkTask task, String messageBody) {
        if (task != null) {
            record.setTaskId(task.getId());
            record.setTaskType(task.getTaskType());
            record.setAnswerId(task.getAnswerId());
            record.setRetryCount(task.getRetryCount());
            if (StringUtils.hasText(task.getErrorMsg())) {
                record.setErrorMsg(truncate(task.getErrorMsg(), MAX_ERROR_MSG));
            }
        }
        record.setMessageBody(messageBody);
    }

    // ==================== 定时补偿 ====================

    /**
     * 定时扫描死信留存表：结案 → 自动重投 → 告警。
     *
     * 与 MarkTaskRecoveryService 的扫描互补：
     * - 后者按 mark_task 状态兜底"消息丢失/进程被杀"；
     * - 这里按死信记录兜底"已进 DLQ 的任务"，并负责告警与人工重投入口。
     */
    @Scheduled(fixedDelayString = "${mark.dead-letter.scan-interval-ms:300000}",
            initialDelayString = "${mark.dead-letter.scan-initial-delay-ms:90000}")
    public void scan() {
        if (!enabled) {
            return;
        }
        try {
            resolveFinished();
            retryPending();
            alertStale();
        } catch (Exception e) {
            log.error("死信补偿扫描异常", e);
        }
    }

    /** 任务已成功或已被删除：自动结案，避免死信看板长期堆积 */
    private void resolveFinished() {
        List<MarkTaskDeadLetter> records = deadLetterMapper.selectList(
                Wrappers.<MarkTaskDeadLetter>lambdaQuery()
                        .in(MarkTaskDeadLetter::getStatus, STATUS_PENDING, STATUS_RETRIED)
                        .orderByAsc(MarkTaskDeadLetter::getUpdateTime)
                        .last("LIMIT " + RESOLVE_BATCH_SIZE));
        for (MarkTaskDeadLetter record : records) {
            MarkTask task = findTask(record);
            if (task == null || Objects.equals(task.getStatus(), 2)) {
                record.setStatus(STATUS_RESOLVED);
                deadLetterMapper.updateById(record);
                log.info("死信记录自动结案: taskNo={}, 原因={}",
                        record.getTaskNo(), task == null ? "任务不存在" : "任务已成功");
            }
        }
    }

    /** 自动重投：只处理冷却期已过、且未达自动重投上限的待处理记录 */
    private void retryPending() {
        LocalDateTime deadline = LocalDateTime.now().minusMinutes(retryBackoffMinutes);
        List<MarkTaskDeadLetter> records = deadLetterMapper.selectList(
                Wrappers.<MarkTaskDeadLetter>lambdaQuery()
                        .eq(MarkTaskDeadLetter::getStatus, STATUS_PENDING)
                        .lt(MarkTaskDeadLetter::getUpdateTime, deadline)
                        .orderByAsc(MarkTaskDeadLetter::getUpdateTime)
                        .last("LIMIT " + scanBatchSize));
        for (MarkTaskDeadLetter record : records) {
            retry(record, false);
        }
    }

    /**
     * 告警：对超过阈值未处理的记录打 error 日志，同一批记录 1 小时内不重复告警。
     * 这是日志级告警，后续接钉钉/企业微信只需要在这里加一个 Webhook 调用。
     */
    private void alertStale() {
        LocalDateTime now = LocalDateTime.now();
        LocalDateTime threshold = now.minusMinutes(alertThresholdMinutes);
        LocalDateTime cooldown = now.minusHours(1);
        List<MarkTaskDeadLetter> stale = deadLetterMapper.selectList(
                Wrappers.<MarkTaskDeadLetter>lambdaQuery()
                        .in(MarkTaskDeadLetter::getStatus, STATUS_PENDING, STATUS_NEED_MANUAL)
                        .lt(MarkTaskDeadLetter::getUpdateTime, threshold)
                        .orderByAsc(MarkTaskDeadLetter::getUpdateTime)
                        .last("LIMIT " + ALERT_BATCH_SIZE));

        int alerted = 0;
        int manual = 0;
        for (MarkTaskDeadLetter record : stale) {
            if (record.getAlertTime() != null && record.getAlertTime().isAfter(cooldown)) {
                continue;
            }
            // 只更新 alert_time，不用 updateById，避免自动填充把 update_time 推后、干扰重投冷却判断
            deadLetterMapper.update(null, Wrappers.<MarkTaskDeadLetter>lambdaUpdate()
                    .eq(MarkTaskDeadLetter::getId, record.getId())
                    .set(MarkTaskDeadLetter::getAlertTime, now));
            alerted++;
            if (Objects.equals(record.getStatus(), STATUS_NEED_MANUAL)) {
                manual++;
            }
        }
        if (alerted > 0) {
            log.error("【死信告警】{} 条死信超过 {} 分钟未处理，其中 {} 条已转人工，"
                            + "请查看 mark_task_dead_letter 或调用 /mark-tasks/dead-letters/retry-pending",
                    alerted, alertThresholdMinutes, manual);
        }
    }

    // ==================== 重投 ====================

    /**
     * 重投单条死信记录。
     *
     * @param manual true=人工触发，跳过冷却期与自动重投上限
     * @return 是否成功重新投递
     */
    private boolean retry(MarkTaskDeadLetter record, boolean manual) {
        MarkTask task = findTask(record);
        if (task == null) {
            record.setStatus(STATUS_RESOLVED);
            deadLetterMapper.updateById(record);
            return false;
        }
        if (Objects.equals(task.getStatus(), 2)) {
            record.setStatus(STATUS_RESOLVED);
            deadLetterMapper.updateById(record);
            return false;
        }
        // 任务正在待消费/处理中：不要再投，交给超时扫描
        if (Objects.equals(task.getStatus(), 0) || Objects.equals(task.getStatus(), 1)) {
            return false;
        }

        int retryTimes = nvl(record.getRetryTimes());
        if (!manual && retryTimes >= maxRetryTimes) {
            record.setStatus(STATUS_NEED_MANUAL);
            deadLetterMapper.updateById(record);
            log.error("死信任务自动重投已达上限，转人工: taskNo={}, retryTimes={}",
                    record.getTaskNo(), retryTimes);
            return false;
        }

        boolean published = recoveryService.retryForSystem(task.getId());
        if (!published) {
            return false;
        }
        record.setTaskId(task.getId());
        record.setStatus(STATUS_RETRIED);
        record.setRetryTimes(retryTimes + 1);
        record.setLastRetryTime(LocalDateTime.now());
        deadLetterMapper.updateById(record);
        log.warn("死信任务已重新投递: taskNo={}, retryTimes={}, manual={}",
                record.getTaskNo(), retryTimes + 1, manual);
        return true;
    }

    /** 人工单条重投：跳过冷却期和次数上限 */
    public boolean retryManually(Long id) {
        MarkTaskDeadLetter record = deadLetterMapper.selectById(id);
        if (record == null) {
            throw new BusinessException("死信记录不存在");
        }
        return retry(record, true);
    }

    /** 人工批量重投：处理待处理与"自动重投达上限"的记录 */
    public Map<String, Integer> retryPendingManually(int limit) {
        int size = Math.min(Math.max(limit, 1), 100);
        List<MarkTaskDeadLetter> records = deadLetterMapper.selectList(
                Wrappers.<MarkTaskDeadLetter>lambdaQuery()
                        .in(MarkTaskDeadLetter::getStatus, STATUS_PENDING, STATUS_NEED_MANUAL)
                        .orderByAsc(MarkTaskDeadLetter::getUpdateTime)
                        .last("LIMIT " + size));
        int success = 0;
        for (MarkTaskDeadLetter record : records) {
            if (retry(record, true)) {
                success++;
            }
        }
        Map<String, Integer> result = new LinkedHashMap<>();
        result.put("total", records.size());
        result.put("success", success);
        return result;
    }

    // ==================== 查询 ====================

    public List<MarkTaskDeadLetter> list(Integer status, int limit) {
        int size = Math.min(Math.max(limit, 1), 200);
        return deadLetterMapper.selectList(Wrappers.<MarkTaskDeadLetter>lambdaQuery()
                .eq(status != null, MarkTaskDeadLetter::getStatus, status)
                .orderByDesc(MarkTaskDeadLetter::getUpdateTime)
                .last("LIMIT " + size));
    }

    public Map<String, Long> stats() {
        Map<String, Long> stats = new LinkedHashMap<>();
        stats.put("pending", countByStatus(STATUS_PENDING));
        stats.put("retried", countByStatus(STATUS_RETRIED));
        stats.put("resolved", countByStatus(STATUS_RESOLVED));
        stats.put("needManual", countByStatus(STATUS_NEED_MANUAL));
        return stats;
    }

    private long countByStatus(int status) {
        return deadLetterMapper.selectCount(Wrappers.<MarkTaskDeadLetter>lambdaQuery()
                .eq(MarkTaskDeadLetter::getStatus, status));
    }

    private MarkTask findTask(MarkTaskDeadLetter record) {
        if (record.getTaskId() != null) {
            MarkTask task = markTaskMapper.selectById(record.getTaskId());
            if (task != null) {
                return task;
            }
        }
        if (!StringUtils.hasText(record.getTaskNo())) {
            return null;
        }
        return markTaskMapper.selectOne(Wrappers.<MarkTask>lambdaQuery()
                .eq(MarkTask::getTaskNo, record.getTaskNo())
                .last("LIMIT 1"));
    }

    private MarkTaskDeadLetter findByTaskNo(String taskNo) {
        return deadLetterMapper.selectOne(Wrappers.<MarkTaskDeadLetter>lambdaQuery()
                .eq(MarkTaskDeadLetter::getTaskNo, taskNo)
                .last("LIMIT 1"));
    }

    private int nvl(Integer value) {
        return value == null ? 0 : value;
    }

    private String truncate(String text, int limit) {
        if (text == null) {
            return null;
        }
        return text.length() <= limit ? text : text.substring(0, limit) + "...";
    }
}
