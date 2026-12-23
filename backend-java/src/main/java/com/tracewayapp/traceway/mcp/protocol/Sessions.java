package com.tracewayapp.traceway.mcp.protocol;

import java.security.SecureRandom;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/** The open sessions of one endpoint. */
final class Sessions {
    private static final String BASE32 = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567";
    /** 130 random bits, as Go's {@code rand.Text}. */
    private static final int ID_LENGTH = 26;
    private static final SecureRandom RANDOM = new SecureRandom();

    private final Map<String, Session> sessions = new ConcurrentHashMap<>();

    static String newId() {
        StringBuilder id = new StringBuilder(ID_LENGTH);
        for (int i = 0; i < ID_LENGTH; i++) {
            id.append(BASE32.charAt(RANDOM.nextInt(BASE32.length())));
        }
        return id.toString();
    }

    /** Null when there is no session of that id, or not any more. */
    Session find(String id) {
        Session session = sessions.get(id);
        if (session != null && !session.live()) {
            close(session);
            return null;
        }
        return session;
    }

    /** Most clients never close a session, so opening one drops those that were left behind. */
    void open(Session session) {
        sessions.values().stream().filter(other -> !other.live()).forEach(this::close);
        sessions.put(session.id, session);
    }

    void close(Session session) {
        sessions.remove(session.id);
        session.close();
    }

    int size() {
        return sessions.size();
    }
}
