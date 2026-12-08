package com.akvicor.aitags;

import org.springframework.stereotype.Component;

import run.halo.app.plugin.BasePlugin;
import run.halo.app.plugin.PluginContext;

import com.akvicor.aitags.security.TaskRegistry;

/**
 * AI 自动标签插件入口。组件由插件 Spring 上下文自动扫描注册。
 * 插件停止时通过 {@link TaskRegistry} 取消全部在途异步补齐任务。
 */
@Component
public class AiTagsPlugin extends BasePlugin {

    private final TaskRegistry taskRegistry;

    public AiTagsPlugin(PluginContext context, TaskRegistry taskRegistry) {
        super(context);
        this.taskRegistry = taskRegistry;
    }

    @Override
    public void stop() {
        if (taskRegistry != null) {
            taskRegistry.shutdown();
        }
        super.stop();
    }
}
