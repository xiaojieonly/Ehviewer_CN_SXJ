package com.hippo.anotherviewer.web.feedback

/**
 * 用户行为信号（docs/plan-2026-11-29-autoharvest-llm-triage.md §4.1）。
 *
 * 同步（App 推送）与下载完成都已有事件可听；Web 直写的收藏/阅读没有——本事件
 * 就是那两处写路径补的**一行发布**，由 [BehaviorEventListener] 消费成观测行。
 * 携带 actionType 是为了让同一事件类型覆盖两种行为，不为每种行为各造一个类。
 *
 * @param gid 画廊 id。
 * @param actionType [FeedbackService.ACTION_FAVORITED] / [FeedbackService.ACTION_READ]。
 */
data class UserActionEvent(
    val gid: Long,
    val actionType: String,
)
