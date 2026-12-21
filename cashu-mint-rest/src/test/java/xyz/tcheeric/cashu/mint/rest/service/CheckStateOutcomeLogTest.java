package xyz.tcheeric.cashu.mint.rest.service;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import xyz.tcheeric.cashu.common.HashToCurveSecret;
import xyz.tcheeric.cashu.entities.rest.nut07.PostCheckStateResponse;
import xyz.tcheeric.cashu.mint.proto.nut.NUT07;
import xyz.tcheeric.cashu.mint.proto.util.RequestCorrelation;

import java.lang.reflect.Method;

import static org.assertj.core.api.Assertions.assertThat;

/** #612: one INFO line per checkstate with counts by state and the correlation id, never a full Y. */
class CheckStateOutcomeLogTest {

    private static final String Y1 = "02599b9ea0a1ad4143706c2a5a4a568ce442dd4313e1cf1f7f0b58a317c1a355ee";
    private static final String Y2 = "02a9acc1e48c25eeeb9289b5031cc57da9fe72f3fe2861d264bdc074209b107ba2";
    private static final String Y3 = "0244eccfc7a348274458bb38044c7f3c389b3c2086c7ec18b5812d2877ab937787";

    @Test
    void logsOneInfoLineWithCountsAndCidAndNoFullY() throws Exception {
        PostCheckStateResponse response = new PostCheckStateResponse();
        response.addResponseState(state(Y1, NUT07.UNSPENT));
        response.addResponseState(state(Y2, NUT07.SPENT));
        response.addResponseState(state(Y3, NUT07.PENDING));
        response.addResponseState(state(Y1, NUT07.SPENT));

        Logger logger = (Logger) LoggerFactory.getLogger(CrossMintCheckStateMerger.class);
        Level previous = logger.getLevel();
        ListAppender<ILoggingEvent> captured = new ListAppender<>();
        captured.start();
        logger.addAppender(captured);
        logger.setLevel(Level.DEBUG);
        String cid = RequestCorrelation.begin();
        try {
            Method m = CrossMintCheckStateMerger.class.getDeclaredMethod("logOutcome", PostCheckStateResponse.class);
            m.setAccessible(true);
            m.invoke(null, response);
        } finally {
            RequestCorrelation.end();
            logger.detachAppender(captured);
            logger.setLevel(previous);
        }

        assertThat(captured.list).filteredOn(e -> e.getLevel() == Level.INFO)
                .singleElement()
                .extracting(ILoggingEvent::getFormattedMessage)
                .isEqualTo("NUT-07 checkstate completed: ys=4 UNSPENT=1 PENDING=1 SPENT=2 cid=" + cid);
        assertThat(cid).hasSize(8);
        for (ILoggingEvent e : captured.list) {
            String line = e.getFormattedMessage();
            assertThat(line).doesNotContain(Y1).doesNotContain(Y2).doesNotContain(Y3)
                    .doesNotContain(Y1.substring(0, 9));
        }
        assertThat(captured.list).filteredOn(e -> e.getLevel() == Level.DEBUG)
                .extracting(ILoggingEvent::getFormattedMessage)
                .contains("NUT-07 checkstate cid=" + cid + " y=" + Y1.substring(0, 8) + ".. state=SPENT");
    }

    @Test
    void currentWithoutScopeLeavesNothingInMdc() {
        assertThat(RequestCorrelation.current()).hasSize(8);
        assertThat(org.slf4j.MDC.get(RequestCorrelation.KEY)).isNull();
    }

    private static PostCheckStateResponse.ResponseState state(String y, String s) {
        PostCheckStateResponse.ResponseState state = new PostCheckStateResponse.ResponseState();
        state.setHashToCurveSecret(HashToCurveSecret.fromString(y));
        state.setState(s);
        return state;
    }
}
