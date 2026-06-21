package com.kakarote.ai_crm.im.ws;

import com.kakarote.ai_crm.entity.VO.ImMessageVO;
import com.kakarote.ai_crm.im.event.ImConversationReadEvent;
import com.kakarote.ai_crm.im.event.ImMessageRecalledEvent;
import com.kakarote.ai_crm.im.event.ImMessageSentEvent;
import com.kakarote.ai_crm.service.ImMessageService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

@Component
public class ImRealtimePushListener {

    @Autowired
    private ImMessageService messageService;

    @Autowired
    private ImPushService pushService;

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void onMessageSent(ImMessageSentEvent event) {
        ImMessageVO vo = messageService.getMessageVO(event.messageId());
        if (vo != null) {
            pushService.pushMessage(event.conversationId(), vo, event.memberUserIds());
        }
    }

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void onMessageRecalled(ImMessageRecalledEvent event) {
        ImMessageVO vo = messageService.getMessageVO(event.messageId());
        if (vo != null) {
            pushService.pushMessage(event.conversationId(), vo, event.memberUserIds());
        }
    }

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void onConversationRead(ImConversationReadEvent event) {
        pushService.pushUnread(event.conversationId(), event.userId());
    }
}
