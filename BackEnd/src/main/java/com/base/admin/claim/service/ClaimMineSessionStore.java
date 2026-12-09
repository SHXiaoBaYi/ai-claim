package com.base.admin.claim.service;

import org.springframework.stereotype.Component;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/** 历史档案 H5 短时会话：authCode 只能用一次，之后靠 session 认人。 */
@Component
public class ClaimMineSessionStore {

    private static final long TTL_MS = 2 * 60 * 60 * 1000L;

    private final Map<String, Entry> sessions = new ConcurrentHashMap<>();

    public String create(String senderId) {
        purge();
        String token = UUID.randomUUID().toString().replace("-", "");
        sessions.put(token, new Entry(senderId, System.currentTimeMillis() + TTL_MS));
        return token;
    }

    public String require(String session) {
        purge();
        if (session == null || session.isBlank()) {
            return "";
        }
        Entry entry = sessions.get(session.trim());
        if (entry == null || entry.expireAt < System.currentTimeMillis()) {
            sessions.remove(session.trim());
            return "";
        }
        return entry.senderId;
    }

    private void purge() {
        long now = System.currentTimeMillis();
        sessions.entrySet().removeIf(item -> item.getValue().expireAt < now);
    }

    private record Entry(String senderId, long expireAt) {
    }
}
