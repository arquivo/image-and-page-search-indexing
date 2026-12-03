package pt.arquivo.imagesearch.indexing;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import org.apache.hadoop.io.DataOutputBuffer;
import org.apache.hadoop.io.Text;
import org.apache.hadoop.io.WritableComparator;
import org.junit.Test;

import pt.arquivo.imagesearch.indexing.utils.SurtSecondarySort;

/** Documents before inlinks, in one group, on one reducer, as the first text job needs. */
public class SurtSecondarySortTest {

    private static byte[] serialized(Text key) throws Exception {
        DataOutputBuffer out = new DataOutputBuffer();
        key.write(out);
        return java.util.Arrays.copyOf(out.getData(), out.getLength());
    }

    private static int sort(Text a, Text b) throws Exception {
        byte[] x = serialized(a), y = serialized(b);
        return new Text.Comparator().compare(x, 0, x.length, y, 0, y.length);
    }

    private static int group(Text a, Text b) throws Exception {
        byte[] x = serialized(a), y = serialized(b);
        return new SurtSecondarySort.SurtGroupingComparator().compare(x, 0, x.length, y, 0, y.length);
    }

    @Test
    public void aSurtsDocumentsComeBeforeItsInlinksAndFormOneGroup() throws Exception {
        String surt = "(pt,example,)/página?x=1";
        Text document = SurtSecondarySort.documentKey(surt);
        Text inlink = SurtSecondarySort.inlinkKey(surt);
        assertTrue(sort(document, inlink) < 0);
        assertEquals(0, group(document, inlink));
        assertEquals(surt, SurtSecondarySort.surt(document));
        assertEquals(surt, SurtSecondarySort.surt(inlink));
    }

    @Test
    public void differentSurtsAreDifferentGroupsEvenWhenOneIsThePrefixOfTheOther() throws Exception {
        Text a = SurtSecondarySort.documentKey("(pt,a,)/");
        Text ab = SurtSecondarySort.inlinkKey("(pt,a,)/b");
        assertNotEquals(0, group(a, ab));
        assertNotEquals(0, group(ab, a));
        assertNotEquals(0, group(SurtSecondarySort.documentKey("(pt,a,)/"), SurtSecondarySort.documentKey("(pt,b,)/")));
    }

    @Test
    public void theKeysOfOneSurtAreNextToEachOtherWhenSorted() throws Exception {
        List<Text> keys = new ArrayList<>();
        for (String surt : new String[] { "(pt,a,)/", "(pt,a,)/b", "(pt,a,)", "(pt,a,)/ç", "(pt,ab,)/" }) {
            keys.add(SurtSecondarySort.inlinkKey(surt));
            keys.add(SurtSecondarySort.documentKey(surt));
            keys.add(SurtSecondarySort.inlinkKey(surt));
        }
        Collections.shuffle(keys, new java.util.Random(3));
        keys.sort((x, y) -> {
            try {
                return sort(x, y);
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        });
        // walking the sorted keys, a group never starts twice and its document key comes first
        java.util.Set<String> seen = new java.util.HashSet<>();
        String current = null;
        boolean inlinkSeen = false;
        for (Text key : keys) {
            String surt = SurtSecondarySort.surt(key);
            if (!surt.equals(current)) {
                assertTrue("group of " + surt + " starts twice", seen.add(surt));
                current = surt;
                inlinkSeen = false;
            }
            boolean isInlink = key.toString().endsWith("1");
            if (!isInlink)
                assertTrue("a document after an inlink for " + surt, !inlinkSeen);
            inlinkSeen |= isInlink;
        }
        assertEquals(5, seen.size());
    }

    @Test
    public void bothKindsOfKeyGoToTheSameReducer() throws Exception {
        SurtSecondarySort.SurtPartitioner partitioner = new SurtSecondarySort.SurtPartitioner();
        int[] used = new int[7];
        for (int i = 0; i < 500; i++) {
            String surt = "(pt,example" + i + ",)/página";
            int d = partitioner.getPartition(SurtSecondarySort.documentKey(surt), null, 7);
            int l = partitioner.getPartition(SurtSecondarySort.inlinkKey(surt), null, 7);
            assertEquals(surt, d, l);
            used[d]++;
        }
        for (int count : used)
            assertTrue("a reducer got nothing: " + java.util.Arrays.toString(used), count > 20);
    }

    @Test
    public void theObjectComparisonAgreesWithTheRawOne() throws Exception {
        Text a = SurtSecondarySort.documentKey("(pt,a,)/x");
        Text b = SurtSecondarySort.inlinkKey("(pt,a,)/x");
        Text c = SurtSecondarySort.inlinkKey("(pt,a,)/y");
        WritableComparator comparator = new SurtSecondarySort.SurtGroupingComparator();
        assertEquals(0, comparator.compare(a, b));
        assertNotEquals(0, comparator.compare(a, c));
    }
}
