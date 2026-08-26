package com.learn.idgen;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class IdLayoutTest {

    @Test
    void defaultsArePositiveAndRoundTrip() {
        IdLayout layout = IdLayout.defaults();
        long id = layout.encode(1, 3, 7, 9);
        assertTrue(id > 0);
        IdComponents decoded = layout.decode(id);
        assertEquals(layout.epochMillis() + 1, decoded.timestamp());
        assertEquals(3, decoded.namespaceId());
        assertEquals(7, decoded.workerId());
        assertEquals(9, decoded.sequence());
    }

    @Test
    void bitWidthsMustSumTo64() {
        assertThrows(
                InvalidIdGeneratorConfigException.class,
                () -> new IdLayout(40, 4, 8, 10, IdLayout.DEFAULT_EPOCH_MILLIS));
    }

    @Test
    void intFieldsCannotExceed31Bits() {
        assertThrows(
                InvalidIdGeneratorConfigException.class,
                () -> new IdLayout(1, 1, 1, 60, 0L));
        assertThrows(
                InvalidIdGeneratorConfigException.class,
                () -> new IdLayout(1, 1, 1, 60, IdLayout.DEFAULT_EPOCH_MILLIS));
    }

    @Test
    void epochMustBePositiveAndNotOverflowWithMaxDelta() {
        assertThrows(
                InvalidIdGeneratorConfigException.class,
                () -> new IdLayout(41, 4, 8, 10, 0L));
        assertThrows(
                InvalidIdGeneratorConfigException.class,
                () -> new IdLayout(41, 4, 8, 10, Long.MAX_VALUE));
    }

    @Test
    void lastIssuableMustBeBelowLongMaxValue() {
        long maxDelta = (1L << 60) - 1;
        long epoch = Long.MAX_VALUE - maxDelta;
        assertThrows(
                InvalidIdGeneratorConfigException.class,
                () -> new IdLayout(60, 1, 1, 1, epoch));
    }

    @Test
    void encodeRejectsOutOfRangeFields() {
        IdLayout layout = IdLayout.defaults();
        assertThrows(TimestampOverflowException.class, () -> layout.encode(-1, 0, 0, 0));
        assertThrows(InvalidIdGeneratorConfigException.class, () -> layout.encode(0, 16, 0, 0));
        assertThrows(InvalidIdGeneratorConfigException.class, () -> layout.encode(0, 0, 256, 0));
        assertThrows(InvalidIdGeneratorConfigException.class, () -> layout.encode(0, 0, 0, 1024));
    }

    @Test
    void allZeroTupleEncodesToZeroButIsAValidBitPattern() {
        assertEquals(0L, IdLayout.defaults().encode(0, 0, 0, 0));
        IdComponents decoded = IdLayout.defaults().decode(0L);
        assertEquals(IdLayout.DEFAULT_EPOCH_MILLIS, decoded.timestamp());
        assertEquals(0, decoded.namespaceId());
        assertEquals(0, decoded.workerId());
        assertEquals(0, decoded.sequence());
    }
}
