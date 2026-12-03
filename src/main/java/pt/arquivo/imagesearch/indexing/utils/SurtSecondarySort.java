package pt.arquivo.imagesearch.indexing.utils;

import java.nio.charset.StandardCharsets;

import org.apache.hadoop.io.Text;
import org.apache.hadoop.io.Writable;
import org.apache.hadoop.io.WritableComparable;
import org.apache.hadoop.io.WritableComparator;
import org.apache.hadoop.io.WritableUtils;
import org.apache.hadoop.mapreduce.Partitioner;

/**
 * Keys that make a reducer see the documents of a SURT before the inlinks that point to it.
 * <p>
 * The first text job joins documents and inlinks by SURT. If the reducer receives the values in no particular order it has to
 * keep every inlink of the SURT in memory until it has seen the documents, which cannot be done for the SURTs with millions of
 * inlinks (the home page of a large site, a social network button) and takes the reducer down. With the documents first, each
 * inlink can be handled as it arrives and forgotten, and a SURT without documents can be skipped without reading its inlinks.
 * <p>
 * The map writes {@code surt + NUL + '0'} for a document and {@code surt + NUL + '1'} for an inlink. The default sort puts the
 * documents of a SURT before its inlinks, the partitioner sends both to the same reducer, and the grouping comparator makes them
 * one group.
 */
public final class SurtSecondarySort {

    public static final char SEPARATOR = '\u0000';
    private static final char DOCUMENT = '0';
    private static final char INLINK = '1';

    private SurtSecondarySort() {
    }

    public static Text documentKey(String surt) {
        return new Text(surt + SEPARATOR + DOCUMENT);
    }

    public static Text inlinkKey(String surt) {
        return new Text(surt + SEPARATOR + INLINK);
    }

    /** The SURT of a key made by {@link #documentKey} or {@link #inlinkKey}; any other key is returned as it is. */
    public static String surt(Text key) {
        String s = key.toString();
        int i = s.indexOf(SEPARATOR);
        return i < 0 ? s : s.substring(0, i);
    }

    /** Length of the SURT part of the key bytes in {@code [start, start + length)}. */
    private static int surtLength(byte[] bytes, int start, int length) {
        for (int i = 0; i < length; i++)
            if (bytes[start + i] == 0)
                return i;
        return length;
    }

    /** Sends documents and inlinks of the same SURT to the same reducer. */
    public static class SurtPartitioner extends Partitioner<Text, Writable> {
        @Override
        public int getPartition(Text key, Writable value, int numPartitions) {
            int length = surtLength(key.getBytes(), 0, key.getLength());
            return (WritableComparator.hashBytes(key.getBytes(), 0, length) & Integer.MAX_VALUE) % numPartitions;
        }
    }

    /** Makes the keys of a SURT (documents and inlinks) one group, ignoring the suffix that orders them. */
    public static class SurtGroupingComparator extends WritableComparator {
        public SurtGroupingComparator() {
            super(Text.class);
        }

        @Override
        public int compare(byte[] b1, int s1, int l1, byte[] b2, int s2, int l2) {
            try {
                // a Text is its length as a variable-size integer, then its bytes
                int n1 = WritableUtils.decodeVIntSize(b1[s1]);
                int n2 = WritableUtils.decodeVIntSize(b2[s2]);
                int start1 = s1 + n1;
                int start2 = s2 + n2;
                return compareBytes(b1, start1, surtLength(b1, start1, l1 - n1), b2, start2, surtLength(b2, start2, l2 - n2));
            } catch (RuntimeException e) {
                throw new IllegalArgumentException(e);
            }
        }

        @Override
        @SuppressWarnings("rawtypes")
        public int compare(WritableComparable a, WritableComparable b) {
            byte[] x = surt((Text) a).getBytes(StandardCharsets.UTF_8);
            byte[] y = surt((Text) b).getBytes(StandardCharsets.UTF_8);
            return compareBytes(x, 0, x.length, y, 0, y.length);
        }
    }
}
