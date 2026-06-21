package com.kakarote.ai_crm.im.ws;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.messaging.simp.SimpMessagingTemplate;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.Map;

@Component
public class ImPresenceService {

    private static final String KEY_PREFIX = "im:online:";
    private static final Duration TTL = Duration.ofSeconds(90);
    public static final String PRESENCE_TOPIC = "/topic/im.presence";

    @Autowired
    private StringRedisTemplate stringRedisTemplate;

    @Autowired
    private SimpMessagingTemplate messagingTemplate;

    public void markOnline(String userId) {
        stringRedisTemplate.opsForValue().set(KEY_PREFIX + userId, "1", TTL);
        messagingTemplate.convertAndSend(PRESENCE_TOPIC, Map.of("userId", userId, "online", true));
    }

    public void refresh(String userId) {
        stringRedisTemplate.expire(KEY_PREFIX + userId, TTL);
    }

    public void markOffline(String userId) {
        stringRedisTemplate.delete(KEY_PREFIX + userId);
        messagingTemplate.convertAndSend(PRESENCE_TOPIC, Map.of("userId", userId, "online", false));
    }

    public boolean isOnline(String userId) {
        return Boolean.TRUE.equals(stringRedisTemplate.hasKey(KEY_PREFIX + userId));
    }
}
