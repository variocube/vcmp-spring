package com.variocube.vcmp.echo;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.variocube.vcmp.VcmpHandler;
import com.variocube.vcmp.VcmpTestBase;
import com.variocube.vcmp.aut.RawClient;
import lombok.val;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * An unsolicited pong frame is a legitimate heartbeat from the peer (RFC 6455 section 5.5.3; e.g. .NET's
 * ClientWebSocket sends one every 30 s). It must neither be logged as a problem nor disturb the session.
 */
class PongTest extends VcmpTestBase {

    @Test
    void unsolicitedPongIsAcceptedSilentlyAndTheSessionKeepsWorking() {
        val logger = (Logger) LoggerFactory.getLogger(VcmpHandler.class);
        val appender = new ListAppender<ILoggingEvent>();
        appender.start();
        logger.addAppender(appender);
        try (val client = new RawClient(BASE_URL + "/echo")) {
            client.sendPong();
            client.send("MSGpong00000001{\"@type\":\"EchoRequest\",\"message\":\"after pong\"}");

            assertThat(client.next()).contains("after pong");
            assertThat(client.isOpen()).isTrue();
        }
        finally {
            logger.detachAppender(appender);
        }
        assertThat(appender.list).noneMatch(event -> event.getLevel().isGreaterOrEqual(Level.WARN));
    }
}
