package com.akvicor.aitags.setting;

/**
 * 插件配置，绑定 plugin-ai-tags-settings 的 default 分组。
 * 同时承载自动标签与自动封面两组配置。
 */
public class TagSettings {

    // ---------- 标签 ----------

    /** 语言模型记录的 metadata.name；留空表示使用 foundation 默认语言模型。 */
    private String modelName;

    /** 单篇文章最多由模型补充的标签数。 */
    private Integer maxTags;

    /** 生成温度。 */
    private Double temperature;

    // ---------- 封面 ----------

    /** 发布时是否自动补齐缺失封面。 */
    private Boolean coverEnabled;

    /** 图片生成模型记录的 metadata.name；留空表示使用 foundation 默认图片模型。 */
    private String imageModelName;

    /** 封面提示词模板，{title} 占位文章标题。 */
    private String coverPrompt;

    /** 封面宽高比。 */
    private String aspectRatio;

    /** 附件存储策略名。 */
    private String policyName;

    /** 附件分组名，可空。 */
    private String groupName;

    // ---------- 摘要 ----------

    /** 发布时是否自动生成 AI 简介摘要。 */
    private Boolean summaryEnabled;

    /** AI 简介字数上限（字），生成与截断均按此值。 */
    private Integer summaryMaxLength;

    /** 服务器目录扫描允许的笔记根目录绝对路径；为空则禁用服务器目录扫描。 */
    private String notesRootDir;

    public String getModelName() {
        return modelName;
    }

    public void setModelName(String modelName) {
        this.modelName = modelName;
    }

    public Integer getMaxTags() {
        return maxTags;
    }

    public void setMaxTags(Integer maxTags) {
        this.maxTags = maxTags;
    }

    public Double getTemperature() {
        return temperature;
    }

    public void setTemperature(Double temperature) {
        this.temperature = temperature;
    }

    public Boolean getCoverEnabled() {
        return coverEnabled;
    }

    public void setCoverEnabled(Boolean coverEnabled) {
        this.coverEnabled = coverEnabled;
    }

    public String getImageModelName() {
        return imageModelName;
    }

    public void setImageModelName(String imageModelName) {
        this.imageModelName = imageModelName;
    }

    public String getCoverPrompt() {
        return coverPrompt;
    }

    public void setCoverPrompt(String coverPrompt) {
        this.coverPrompt = coverPrompt;
    }

    public String getAspectRatio() {
        return aspectRatio;
    }

    public void setAspectRatio(String aspectRatio) {
        this.aspectRatio = aspectRatio;
    }

    public String getPolicyName() {
        return policyName;
    }

    public void setPolicyName(String policyName) {
        this.policyName = policyName;
    }

    public String getGroupName() {
        return groupName;
    }

    public void setGroupName(String groupName) {
        this.groupName = groupName;
    }

    public Boolean getSummaryEnabled() {
        return summaryEnabled;
    }

    public void setSummaryEnabled(Boolean summaryEnabled) {
        this.summaryEnabled = summaryEnabled;
    }

    public Integer getSummaryMaxLength() {
        return summaryMaxLength;
    }

    public void setSummaryMaxLength(Integer summaryMaxLength) {
        this.summaryMaxLength = summaryMaxLength;
    }

    public String getNotesRootDir() {
        return notesRootDir;
    }

    public void setNotesRootDir(String notesRootDir) {
        this.notesRootDir = notesRootDir;
    }
}
