package com.tencent.service.finance;

import org.junit.jupiter.api.Test;

import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SessionArchiveMessageMetaTest {

    @Test
    void parsesExternalFromObject_secondsMsgtime() {
        String plain =
                """
                {"msgtype":"text","msgtime":"1700000000","roomid":"r1",
                "from":{"external_userid":"wmABCDEF"},"msgid":"m1"}
                """;
        Optional<SessionArchiveMessageMeta.Parsed> p =
                SessionArchiveMessageMeta.parse(plain, "m-api");
        assertTrue(p.isPresent());
        assertEquals(1_700_000_000_000L, p.get().msgTimeEpochMs());
        assertEquals(SessionArchiveMessageMeta.SenderRole.EXTERNAL, p.get().senderRole());
        assertEquals("r1", p.get().roomId());
    }

    @Test
    void parsesInternalFromObject_millisMsgtime() {
        String plain =
                """
                {"msgtype":"text","msgtime":1700000000000,"roomid":"r2",
                "from":{"userid":"zhang"},"msgid":"m2"}
                """;
        Optional<SessionArchiveMessageMeta.Parsed> p =
                SessionArchiveMessageMeta.parse(plain, "m-api");
        assertTrue(p.isPresent());
        assertEquals(SessionArchiveMessageMeta.SenderRole.INTERNAL, p.get().senderRole());
        assertEquals(1_700_000_000_000L, p.get().msgTimeEpochMs());
    }

    @Test
    void nonGroupReturnsEmpty() {
        String plain =
                """
                {"msgtype":"text","msgtime":"1700000000","from":{"userid":"zhang"}}
                """;
        Optional<SessionArchiveMessageMeta.Parsed> p =
                SessionArchiveMessageMeta.parse(plain, "m-api");
        assertTrue(p.isEmpty());
    }
}
