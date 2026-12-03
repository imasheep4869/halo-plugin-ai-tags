package com.akvicor.aitags;

import org.springframework.stereotype.Component;

import run.halo.app.plugin.BasePlugin;
import run.halo.app.plugin.PluginContext;

/**
 * AI 自动标签插件入口。组件由插件 Spring 上下文自动扫描注册。
 */
@Component
public class AiTagsPlugin extends BasePlugin {

    public AiTagsPlugin(PluginContext context) {
        super(context);
    }
}
