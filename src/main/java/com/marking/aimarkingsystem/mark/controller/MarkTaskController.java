package com.marking.aimarkingsystem.mark.controller;

import com.marking.aimarkingsystem.common.annotation.OperationLog;
import com.marking.aimarkingsystem.common.annotation.RequiresPermission;
import com.marking.aimarkingsystem.common.result.Result;
import com.marking.aimarkingsystem.mark.entity.MarkTaskDeadLetter;
import com.marking.aimarkingsystem.mark.service.MarkTaskDeadLetterService;
import com.marking.aimarkingsystem.mark.service.MarkTaskRecoveryService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

/**
 * 异步阅卷任务运维接口。
 *
 * 两类能力：
 * 1. 任务级重投：按 mark_task 主键重投失败/死信任务；
 * 2. 死信看板：查看 mark_task_dead_letter、按状态统计、单条/批量重投。
 *
 * 自动补偿由两个定时任务完成：
 * - MarkTaskRecoveryService 扫 mark_task 的 0/1/3 状态；
 * - MarkTaskDeadLetterService 扫死信留存表并告警。
 */
@Tag(name = "阅卷任务", description = "异步批改任务的重试与死信补偿")
@RestController
@RequestMapping("/mark-tasks")
public class MarkTaskController {

    private final MarkTaskRecoveryService recoveryService;
    private final MarkTaskDeadLetterService deadLetterService;

    public MarkTaskController(MarkTaskRecoveryService recoveryService,
                              MarkTaskDeadLetterService deadLetterService) {
        this.recoveryService = recoveryService;
        this.deadLetterService = deadLetterService;
    }

    @Operation(summary = "重试失败/死信任务",
            description = "仅允许失败(3)或死信(4)状态的任务重投；成功后任务回到待消费(0)并重新发消息")
    @OperationLog(module = "阅卷任务", action = "重试任务")
    @RequiresPermission({"ROLE_ADMIN", "ROLE_TEACHER"})
    @PostMapping("/{id}/retry")
    public Result<String> retry(@Parameter(description = "任务ID") @PathVariable Long id) {
        return Result.success("已重新投递", recoveryService.retry(id));
    }

    @Operation(summary = "查询死信记录",
            description = "按状态筛选死信留存记录：0待处理 1已重投待结果 2已解决 3需人工")
    @RequiresPermission({"ROLE_ADMIN"})
    @GetMapping("/dead-letters")
    public Result<List<MarkTaskDeadLetter>> deadLetters(
            @Parameter(description = "状态，不传则查全部") @RequestParam(required = false) Integer status,
            @Parameter(description = "返回条数，默认 50") @RequestParam(defaultValue = "50") Integer limit) {
        return Result.success(deadLetterService.list(status, limit));
    }

    @Operation(summary = "死信状态统计", description = "返回待处理/已重投/已解决/需人工的数量")
    @RequiresPermission({"ROLE_ADMIN"})
    @GetMapping("/dead-letters/stats")
    public Result<Map<String, Long>> deadLetterStats() {
        return Result.success(deadLetterService.stats());
    }

    @Operation(summary = "人工重投单条死信",
            description = "跳过冷却期与自动重投次数上限，适合排查完失败原因后手动补跑")
    @OperationLog(module = "阅卷任务", action = "重投死信")
    @RequiresPermission({"ROLE_ADMIN"})
    @PostMapping("/dead-letters/{id}/retry")
    public Result<Boolean> retryDeadLetter(
            @Parameter(description = "死信记录ID") @PathVariable Long id) {
        return Result.success("操作完成", deadLetterService.retryManually(id));
    }

    @Operation(summary = "批量重投死信",
            description = "处理待处理与需人工的记录，返回总数与成功数")
    @OperationLog(module = "阅卷任务", action = "批量重投死信")
    @RequiresPermission({"ROLE_ADMIN"})
    @PostMapping("/dead-letters/retry-pending")
    public Result<Map<String, Integer>> retryPendingDeadLetters(
            @Parameter(description = "最多处理条数，默认 20") @RequestParam(defaultValue = "20") Integer limit) {
        return Result.success("操作完成", deadLetterService.retryPendingManually(limit));
    }
}
