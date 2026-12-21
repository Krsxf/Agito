package com.agito.anime.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;

/**
 * 内容合规配置：观看跳转只允许前往正版合作平台白名单。
 * 使用 ConfigurationProperties 绑定 YAML 列表，避免 @Value 无法读取列表导致白名单失效。
 */
@Data
@Component
@ConfigurationProperties(prefix = "anime.compliance")
public class ComplianceProperties {

    /** 正版平台名称白名单；配置缺失时保持空集合，跳转侧按 fail-closed 原则拒绝。 */
    private List<String> platformWhitelist = new ArrayList<>();
}
