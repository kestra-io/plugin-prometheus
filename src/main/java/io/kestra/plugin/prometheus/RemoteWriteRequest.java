package io.kestra.plugin.prometheus;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Collection;
import java.util.List;
import java.util.Map;

/**
 * Minimal protobuf encoder for the remote write 1.0 {@code WriteRequest}:
 *
 * <pre>
 * message WriteRequest { repeated TimeSeries timeseries = 1; }
 * message TimeSeries   { repeated Label labels = 1; repeated Sample samples = 2; }
 * message Label        { string name = 1; string value = 2; }
 * message Sample       { double value = 1; int64 timestamp = 2; }
 * </pre>
 *
 * Hand-written so the plugin needs no protobuf runtime or generated classes.
 */
final class RemoteWriteRequest {
    private static final int WIRE_VARINT = 0;
    private static final int WIRE_FIXED64 = 1;
    private static final int WIRE_LENGTH_DELIMITED = 2;

    private RemoteWriteRequest() {
    }

    /**
     * A time series: its labels, sorted by name and including {@code __name__}, and its samples in timestamp order.
     */
    record Series(Map<String, String> labels, List<Sample> samples) {
    }

    record Sample(double value, long timestamp) {
    }

    static byte[] encode(Collection<Series> series) {
        var request = new ByteArrayOutputStream();
        for (Series s : series) {
            writeMessage(request, 1, encodeSeries(s));
        }
        return request.toByteArray();
    }

    private static byte[] encodeSeries(Series series) {
        var out = new ByteArrayOutputStream();
        for (Map.Entry<String, String> label : series.labels().entrySet()) {
            var encoded = new ByteArrayOutputStream();
            writeString(encoded, 1, label.getKey());
            writeString(encoded, 2, label.getValue());
            writeMessage(out, 1, encoded.toByteArray());
        }
        for (Sample sample : series.samples()) {
            var encoded = new ByteArrayOutputStream();
            writeTag(encoded, 1, WIRE_FIXED64);
            long bits = Double.doubleToRawLongBits(sample.value());
            for (int i = 0; i < 8; i++) {
                encoded.write((int) (bits >>> (8 * i)) & 0xFF);
            }
            writeTag(encoded, 2, WIRE_VARINT);
            writeVarint(encoded, sample.timestamp());
            writeMessage(out, 2, encoded.toByteArray());
        }
        return out.toByteArray();
    }

    private static void writeString(ByteArrayOutputStream out, int field, String value) {
        writeMessage(out, field, value.getBytes(StandardCharsets.UTF_8));
    }

    private static void writeMessage(ByteArrayOutputStream out, int field, byte[] bytes) {
        writeTag(out, field, WIRE_LENGTH_DELIMITED);
        writeVarint(out, bytes.length);
        out.writeBytes(bytes);
    }

    private static void writeTag(ByteArrayOutputStream out, int field, int wireType) {
        writeVarint(out, ((long) field << 3) | wireType);
    }

    // A negative int64 is written as its 64-bit two's complement, in 10 bytes, as protobuf requires.
    private static void writeVarint(ByteArrayOutputStream out, long value) {
        while ((value & ~0x7FL) != 0) {
            out.write((int) ((value & 0x7F) | 0x80));
            value >>>= 7;
        }
        out.write((int) value);
    }
}
