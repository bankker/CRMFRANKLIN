package com.kakarote.ai_crm.controller;

import cn.hutool.core.util.StrUtil;
import com.kakarote.ai_crm.common.auth.RequirePermission;
import com.kakarote.ai_crm.common.result.Result;
import com.kakarote.ai_crm.entity.BO.ImSendMessageBO;
import com.kakarote.ai_crm.entity.PO.ImConversation;
import com.kakarote.ai_crm.entity.VO.ImMessageVO;
import com.kakarote.ai_crm.service.ImConversationService;
import com.kakarote.ai_crm.service.ImMessageService;
import com.kakarote.ai_crm.utils.UserUtil;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

@Tag(name = "即时通讯")
@RestController
@RequestMapping("/im")
public class ImController {

    @Autowired
    private ImConversationService conversationService;

    @Autowired
    private ImMessageService messageService;

    @PostMapping("/conversations/direct")
    @Operation(summary = "查找或创建与某用户的私聊会话")
    @RequirePermission("im")
    public Result<Map<String, String>> openDirect(@RequestBody Map<String, Object> body) {
        Long peerId = parseLong(body.get("userId"));
        ImConversation conv = conversationService.getOrCreateDirect(UserUtil.getUserId(), peerId);
        return Result.ok(Map.of("conversationId", String.valueOf(conv.getId())));
    }

    @GetMapping("/conversations/{id}/messages")
    @Operation(summary = "会话历史消息")
    @RequirePermission("im")
    public Result<List<ImMessageVO>> history(@PathVariable("id") Long conversationId,
                                             @RequestParam(value = "beforeId", required = false) Long beforeId,
                                             @RequestParam(value = "limit", defaultValue = "30") int limit) {
        conversationService.assertMember(conversationId, UserUtil.getUserId());
        return Result.ok(messageService.history(conversationId, beforeId, limit));
    }

    @PostMapping("/messages")
    @Operation(summary = "发送消息")
    @RequirePermission("im")
    public Result<ImMessageVO> send(@RequestBody ImSendMessageBO bo) {
        return Result.ok(messageService.send(UserUtil.getUserId(), bo));
    }

    @PostMapping("/messages/{id}/recall")
    @Operation(summary = "撤回消息")
    @RequirePermission("im")
    public Result<ImMessageVO> recall(@PathVariable("id") Long messageId) {
        return Result.ok(messageService.recall(messageId, UserUtil.getUserId()));
    }

    @PostMapping("/conversations/{id}/read")
    @Operation(summary = "标记已读")
    @RequirePermission("im")
    public Result<String> read(@PathVariable("id") Long conversationId) {
        messageService.markRead(conversationId, UserUtil.getUserId());
        return Result.ok("ok");
    }

    private Long parseLong(Object o) {
        if (o == null) {
            return null;
        }
        String s = String.valueOf(o).trim();
        return StrUtil.isBlank(s) ? null : Long.valueOf(s);
    }
}
