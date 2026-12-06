package com.marking.aimarkingsystem.common.controller;

import com.marking.aimarkingsystem.common.result.Result;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 容器平台（Railway / Docker）健康检查。
 *
 * 不依赖数据库、Redis、RabbitMQ：只要 Spring 上下文启动完成就返回 200，
 * 避免外部依赖抖动导致平台误判实例不健康而反复重启。
 * 依赖的真实连通性由业务接口和日志暴露。
 */
@RestController
public class HealthController {

    @GetMapping("/health")
    public Result<String> health() {
        return Result.success("UP");
    }
}
