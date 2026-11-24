package pt.arquivo.imagesearch.indexing.utils;

import java.io.*;
import java.net.HttpURLConnection;
import java.net.MalformedURLException;
import java.net.URL;
import java.net.URLConnection;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.*;
import java.util.function.Consumer;
import java.util.regex.Pattern;

import org.apache.commons.io.FileUtils;
import org.apache.commons.io.IOUtils;
import pt.arquivo.imagesearch.indexing.ImageIndexerWithDupsJob;
import pt.arquivo.imagesearch.indexing.processors.InformationExtractor;

import org.apache.commons.codec.digest.DigestUtils;
import org.apache.log4j.Logger;
import org.archive.format.warc.WARCConstants;
import org.archive.io.ArchiveReader;
import org.archive.io.ArchiveRecord;
import org.archive.io.arc.ARCReader;
import org.archive.io.arc.ARCReaderFactory;
import org.archive.io.arc.ARCRecord;
import org.archive.io.warc.WARCReaderFactory;
import org.archive.io.warc.WARCRecord;

/**
 * Utility methods for image search
 */
public class ImageSearchIndexingUtil {

    public static final int MAXIMUM_RECORD_SIZE_MB = 32;
    private static Logger logger = Logger.getLogger(ImageSearchIndexingUtil.class);


    /**
     * Pattern to find pages that are in UTF_8 but encoded in ISO_8859_1
     */
    static Pattern UTF8_MISMATCH = Pattern.compile("Ã©|Ã¡|Ã£|Ã§|Ã°|Ãµ|Ã´|Ã³|Â®|Ã‡|ÃŠ|Ã•|Ã¨|Ãª|Ã«|Ã±|Ã¹|Ãº|Ã»|Â£");


    /**
     * URL split pattern to generate URL tokens
     */
    private static final String SPLIT_PATTERN = "[\\p{Punct}\b]+";


    /**
     * Generate MD5 hash
     *
     * @param content string to be hashes
     * @return MD5 hash
     */
    public static String md5ofString(String content) {
        return DigestUtils.md5Hex(content);
    }


    /**
     * Parses a ARC record and extracts image and page information
     *
     * @param arcURL arc URL
     * @param context Hadoop context
     * @param consumer object to send back the processed object
     */
    public static void readArcRecords(String arcURL, InformationExtractor context, Consumer<ARCRecord> consumer) {
        logger.debug("Reading ARC records for: " + arcURL);
        ARCReader reader;
        try {
            reader = ARCReaderFactory.get(arcURL);
        } catch (Exception e) {
            context.getCounter(ImageIndexerWithDupsJob.IMAGE_COUNTERS.WARCS_FAILED).increment(1);
            return;
        }
        readArcRecords(reader, arcURL, true, context, consumer);
    }

    /**
     * Same as {@link #readArcRecords(String, InformationExtractor, Consumer)} for an ARC that arrives as a stream, read once from
     * start to end. If the stream fails with a {@link ResumableHttpInputStream.DownloadException} the failure is thrown (as an
     * {@link UncheckedIOException}) so that the task fails, instead of being taken for a broken ARC and leaving a partial result.
     *
     * @param arcName ARC name
     * @param in      the ARC, from its first byte; the caller closes it
     */
    public static void readArcRecords(String arcName, InputStream in, InformationExtractor context, Consumer<ARCRecord> consumer) {
        logger.debug("Reading ARC records for: " + arcName);
        ArchiveReader reader;
        try {
            reader = ARCReaderFactory.get(arcName, in, true);
        } catch (Exception e) {
            throwIfFatal(e);
            context.getCounter(ImageIndexerWithDupsJob.IMAGE_COUNTERS.WARCS_FAILED).increment(1);
            logger.error("Exception starting reading ARC " + arcName, e);
            return;
        }
        readArcRecords(reader, arcName, false, context, consumer);
    }

    private static void readArcRecords(ArchiveReader reader, String arcURL, boolean deleteFileOnFailure, InformationExtractor context, Consumer<ARCRecord> consumer) {
        int records = 0;
        int errors = 0;

        reader.setStrict(true);
        Iterator<ArchiveRecord> ii = reader.iterator();

        try {
            while (ii.hasNext()) {
                ARCRecord record;
                try {
                    record = (ARCRecord) ii.next();
                } catch (RuntimeException e) {
                    errors++;
                    // skip this record
                    context.getCounter(ImageIndexerWithDupsJob.IMAGE_COUNTERS.RECORD_NEXT_FAILED).increment(1);
                    logger.error("Exception reading next (W)ARC record", e);
                    throw e;
                }
                try {
                    consumer.accept(record);
                    context.getCounter(ImageIndexerWithDupsJob.IMAGE_COUNTERS.RECORDS_READ).increment(1);
                } catch (RuntimeException e) {
                    throwIfFatal(e);
                    context.getCounter(ImageIndexerWithDupsJob.IMAGE_COUNTERS.RECORDS_FAILED).increment(1);
                    logger.error("Exception reading (W)ARC record", e);
                    errors++;
                }

                ++records;
                if (record.hasErrors()) {
                    errors += record.getErrors().size();
                }
            }
            logger.debug("records: " + records);
            logger.debug("errors: " + errors);
            if (reader != null) {
                try {
                    reader.close();
                } catch (IOException e) {
                    logger.debug("error closing ArchiveReader" + e.getMessage());
                }

            }
        } catch (RuntimeException e) {
            throwIfFatal(e);
            context.getCounter(ImageIndexerWithDupsJob.IMAGE_COUNTERS.WARCS_FAILED_STREAM).increment(1);
            logger.error("Exception reading ARC bytes, WARCNAME: " + arcURL + " " + e.getMessage());
            if (!e.getMessage().startsWith("Retried") && !e.getMessage().startsWith("java.util.zip.ZipException: Corrupt GZIP trailer") && !e.getMessage().startsWith("(Record start") && !e.getMessage().startsWith("java.io.IOException: Record STARTING at")){
                if (deleteFileOnFailure)
                    FileUtils.deleteQuietly(new File(arcURL));
                throw e;
            }

        }

    }


    /**
     * Get ARC record content bytes to be used to convert to HTML or image
     *
     * @param record ARC record obbject
     * @return byte array
     * @throws IOException failed parsing the data
     */
    public static byte[] getRecordContentBytes(ARCRecord record) throws IOException {
        record.skipHttpHeader();/*Skipping http headers to only get the content bytes*/
        byte[] buffer = new byte[1024 * 16];
        int len = record.read(buffer, 0, buffer.length);
        ByteArrayOutputStream contentBuffer =
                new ByteArrayOutputStream(1024 * MAXIMUM_RECORD_SIZE_MB * 1000); /*Max record size: 32Mb*/
        contentBuffer.reset();
        while (len != -1) {
            contentBuffer.write(buffer, 0, len);
            len = record.read(buffer, 0, buffer.length);
        }
        record.close();
        return contentBuffer.toByteArray();
    }

    public static void readWarcRecords(String warcURL, InformationExtractor context, Consumer<WARCRecordResponseEncapsulated> consumer) {
        logger.debug("Reading WARC records for: " + warcURL);
        ArchiveReader reader = null;
        try {
            reader = WARCReaderFactory.get(warcURL);
        } catch (Exception e) {
            context.getCounter(ImageIndexerWithDupsJob.IMAGE_COUNTERS.WARCS_FAILED).increment(1);
            logger.error("Exception starting reading WARC", e);
            return;
        }
        readWarcRecords(reader, warcURL, true, context, consumer);
    }

    /**
     * Same as {@link #readWarcRecords(String, InformationExtractor, Consumer)} for a WARC that arrives as a stream, read once from
     * start to end, so that nothing has to be stored locally. If the stream fails with a
     * {@link ResumableHttpInputStream.DownloadException} the failure is thrown (as an {@link UncheckedIOException}) so that the
     * task fails, instead of being taken for a broken WARC and leaving a partial result.
     *
     * @param warcName WARC name
     * @param in       the WARC, from its first byte; the caller closes it
     */
    public static void readWarcRecords(String warcName, InputStream in, InformationExtractor context, Consumer<WARCRecordResponseEncapsulated> consumer) {
        logger.debug("Reading WARC records for: " + warcName);
        ArchiveReader reader;
        try {
            reader = WARCReaderFactory.get(warcName, in, true);
        } catch (Exception e) {
            throwIfFatal(e);
            context.getCounter(ImageIndexerWithDupsJob.IMAGE_COUNTERS.WARCS_FAILED).increment(1);
            logger.error("Exception starting reading WARC " + warcName, e);
            return;
        }
        readWarcRecords(reader, warcName, false, context, consumer);
    }

    /**
     * The output of the task could not be written. Thrown through the record loops, which otherwise count a failure while
     * handling a record as a bad record and carry on, so that the task fails instead of silently losing documents.
     */
    public static class OutputWriteException extends RuntimeException {
        public OutputWriteException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    /** Throws the download failure or the output failure, if that is what the exception (or one of its causes) is. */
    static void throwIfFatal(Throwable t) {
        int depth = 0;
        for (Throwable c = t; c != null && depth < 12; c = c.getCause(), depth++) {
            if (c instanceof ResumableHttpInputStream.DownloadException)
                throw new UncheckedIOException((IOException) c);
            if (c instanceof OutputWriteException)
                throw (OutputWriteException) c;
        }
    }

    private static void readWarcRecords(ArchiveReader reader, String warcURL, boolean deleteFileOnFailure, InformationExtractor context, Consumer<WARCRecordResponseEncapsulated> consumer) {
        int records = 0;
        int errors = 0;
        reader.setStrict(true);
        Iterator<ArchiveRecord> ii = reader.iterator();

        // A record that cannot be parsed or consumed is skipped. If the stream itself breaks (truncated gzip, bad record
        // header) the records already read are kept and the rest of this file is given up, so the file does not abort its batch.
        try {
            while (ii.hasNext()) {
                WARCRecord warcRecord = (WARCRecord) ii.next();
                try {
                    WARCRecordResponseEncapsulated record = parseWarcRecord(warcRecord, context);
                    records++;
                    if (record != null)
                        consumer.accept(record);
                } catch (RuntimeException re) {
                    throwIfFatal(re);
                    context.getCounter(ImageIndexerWithDupsJob.IMAGE_COUNTERS.RECORDS_FAILED).increment(1);
                    errors++;
                    logger.error("Exception reading WARC record, skipping it, WARCNAME: " + warcURL, re);
                }
            }
        } catch (RuntimeException e) {
            throwIfFatal(e);
            context.getCounter(ImageIndexerWithDupsJob.IMAGE_COUNTERS.RECORD_NEXT_FAILED).increment(1);
            context.getCounter(ImageIndexerWithDupsJob.IMAGE_COUNTERS.WARCS_FAILED_STREAM).increment(1);
            if (deleteFileOnFailure)
                FileUtils.deleteQuietly(new File(warcURL));
            logger.error("Exception reading WARC bytes after " + records + " records, rest of the file skipped, WARCNAME: " + warcURL + " " + e.getMessage());
        }

        logger.info("WARCS RECORDS READ: " + records + " ERRORS: " + errors);
        if (reader != null) {
            try {
                reader.close();
            } catch (IOException | RuntimeException e) {
                logger.debug("error closing ArchiveReader" + e.getMessage());
            }
        }

    }

    /**
     * Parses a WARC record and extracts image and page information
     *
     * @param warcRecord warc record
     * @param context Hadoop context
     * @return object to send back the processed object
     */
    public static WARCRecordResponseEncapsulated parseWarcRecord(WARCRecord warcRecord, InformationExtractor context){
        String warcRecordType = (String) warcRecord.getHeader().getHeaderValue(WARCConstants.HEADER_KEY_TYPE);
        String warcRecordMimetype = warcRecord.getHeader().getMimetype();
        String warcName = ((String) warcRecord.getHeader().getHeaderValue(WARCConstants.READER_IDENTIFIER_FIELD_KEY));

        try {
            if (warcRecordType.equalsIgnoreCase(WARCConstants.WARCRecordType.resource.toString())) {
                Map<String, Object> headers = new HashMap<>();
                headers.put(WARCConstants.CONTENT_LENGTH.toLowerCase(), String.valueOf(warcRecord.getHeader().getContentLength()));
                headers.put(WARCConstants.CONTENT_TYPE.toLowerCase(), warcRecordMimetype);
                headers.put(WARCConstants.MIMETYPE_FIELD_KEY.toLowerCase(), warcRecordMimetype);

                context.getCounter(ImageIndexerWithDupsJob.IMAGE_COUNTERS.RECORDS_READ).increment(1);
                return new WARCRecordResponseEncapsulated(warcRecord, headers, warcName);

            } else {
                context.getCounter(ImageIndexerWithDupsJob.IMAGE_COUNTERS.RECORDS_READ).increment(1);
                return new WARCRecordResponseEncapsulated(warcRecord, warcName);
            }

        } catch (InvalidWARCResponseIOException e) {
            /* This is not a WARCResponse; skip */
        } catch (IOException e) {
            context.getCounter(ImageIndexerWithDupsJob.IMAGE_COUNTERS.RECORDS_FAILED).increment(1);
            logger.error("IO Exception reading WARCrecord WARCNAME: " + warcName + " " + e.getMessage());
        } catch (Exception e) {
            context.getCounter(ImageIndexerWithDupsJob.IMAGE_COUNTERS.RECORDS_FAILED).increment(1);
            logger.error("Exception reading WARCrecord WARCNAME: " + warcName + " " + e.getMessage());
        }
        return null;
    }

    /**
     * Guess encoding from page bytes
     *
     * @param bytes page as a byte array
     * @return page encoding code
     */
    public static String guessEncoding(byte[] bytes) {
        String DEFAULT_ENCODING = "UTF-8";
        org.mozilla.universalchardet.UniversalDetector detector =
                new org.mozilla.universalchardet.UniversalDetector(null);
        detector.handleData(bytes, 0, bytes.length);
        detector.dataEnd();
        String encoding = detector.getDetectedCharset();
        detector.reset();
        if (encoding == null) {
            encoding = DEFAULT_ENCODING;
        }
        return encoding;
    }

    /**
     * Decode page from generated encoding. Tries to reencode UTF-8/ISO_8859_1 mismatches
     *
     * @param arcRecordBytes page HTML bytes
     * @param context context used to increment counters
     * @return page HTML as String
     * @throws IOException if page is malformed
     */
    public static String decode(byte[] arcRecordBytes, InformationExtractor context) throws IOException {
        String recordEncoding = ImageSearchIndexingUtil.guessEncoding(arcRecordBytes);
        InputStream is = new ByteArrayInputStream(arcRecordBytes);
        String html = IOUtils.toString(is, recordEncoding);
        //if the chars in UTF8_MISMATCH were detected, this means that the page is in UTF_8 but encoded in ISO_8859_1
        //if we re-encode the string, the accented chars will be correctly represented
        if (ImageSearchIndexingUtil.UTF8_MISMATCH.matcher(html).find()){
            context.getCounter(ImageIndexerWithDupsJob.PAGE_COUNTERS.PAGE_UTF8_MISMATCH).increment(1);
            byte[] b = html.getBytes(StandardCharsets.ISO_8859_1);
            String newHtml = new String(b, StandardCharsets.UTF_8);
            //if the chars are detected again, the page is beyond repair and the initial encoding is used
            if (!ImageSearchIndexingUtil.UTF8_MISMATCH.matcher(newHtml).find()){
                context.getCounter(ImageIndexerWithDupsJob.PAGE_COUNTERS.PAGE_UTF8_MISMATCH_DOUBLE).increment(1);
                html = newHtml;
            }
        }

        return html;
    }


    private static final String WINDOWS_1252_C1 = "\u20ac\u0081\u201a\u0192\u201e\u2026\u2020\u2021\u02c6\u2030\u0160\u2039\u0152\u008d\u017d\u008f"
            + "\u0090\u2018\u2019\u201c\u201d\u2022\u2013\u2014\u02dc\u2122\u0161\u203a\u0153\u009d\u017e\u0178";

    /**
     * Decodes the percent-escapes of a URL ("%C3%A7" and "+" for a space, as URLDecoder does). A sequence of escapes that is
     * valid UTF-8 is read as UTF-8, a byte that is not is read as windows-1252, so that the Latin-1 query strings of older
     * sites ("servi%e7o") give "serviço" and not U+FFFD. A malformed escape ("%zz", a "%" at the end) leaves the URL as it is.
     *
     * @param url URL, possibly with percent-escapes
     * @return the URL with the escapes decoded
     */
    public static String decodeUrlEscapes(String url) {
        if (url == null || url.indexOf('%') < 0 && url.indexOf('+') < 0)
            return url;
        StringBuilder out = new StringBuilder(url.length());
        byte[] pending = new byte[url.length() / 3 + 1];
        int count = 0;
        for (int i = 0; i < url.length(); i++) {
            char c = url.charAt(i);
            if (c == '%') {
                if (i + 2 >= url.length())
                    return url;
                int hi = Character.digit(url.charAt(i + 1), 16);
                int lo = Character.digit(url.charAt(i + 2), 16);
                if (hi < 0 || lo < 0)
                    return url;
                pending[count++] = (byte) (hi << 4 | lo);
                i += 2;
                continue;
            }
            if (count > 0) {
                appendEscapedBytes(out, pending, count);
                count = 0;
            }
            out.append(c == '+' ? ' ' : c);
        }
        if (count > 0)
            appendEscapedBytes(out, pending, count);
        return out.toString();
    }

    private static void appendEscapedBytes(StringBuilder out, byte[] b, int length) {
        int i = 0;
        while (i < length) {
            int lead = b[i] & 0xFF;
            int size = lead < 0x80 ? 1 : lead >= 0xC2 && lead <= 0xDF ? 2 : lead >= 0xE0 && lead <= 0xEF ? 3 : lead >= 0xF0 && lead <= 0xF4 ? 4 : 0;
            if (size > 0 && i + size <= length && isUtf8Sequence(b, i, size)) {
                out.append(new String(b, i, size, StandardCharsets.UTF_8));
                i += size;
            } else {
                out.append(lead >= 0x80 && lead < 0xA0 ? WINDOWS_1252_C1.charAt(lead - 0x80) : (char) lead);
                i++;
            }
        }
    }

    private static boolean isUtf8Sequence(byte[] b, int from, int size) {
        if (size == 1)
            return true;
        int lead = b[from] & 0xFF;
        for (int k = 1; k < size; k++) {
            int c = b[from + k] & 0xFF;
            if (c < 0x80 || c > 0xBF)
                return false;
        }
        int second = b[from + 1] & 0xFF;
        if (lead == 0xE0)
            return second >= 0xA0;
        if (lead == 0xED)
            return second <= 0x9F;
        if (lead == 0xF0)
            return second >= 0x90;
        if (lead == 0xF4)
            return second <= 0x8F;
        return true;
    }

    /**
     * Remove symbols from URL to transform into tokens
     *
     * @param toParse URL
     * @return URL ready to split into tokens
     */
    public static String parseURL(String toParse) {
        if (toParse.startsWith("hash:"))
            return "";
        return cleanPunctuation(toParse).trim();
    }

    /**
     * Remove punctuation fron string
     *
     * @param toParse string to parse
     * @return string without punctuation
     */
    public static String cleanPunctuation(String toParse) {
        return String.join(" ", toParse.split(SPLIT_PATTERN)).replaceAll("\\s+", " ");
    }

    /**
     * Transform DateTime objects into String dates in the form yyyyMMddHHmmss
     *
     * @param timestamps Array of timestamp objects
     * @return Array of yyyyMMddHHmmss strings
     */
    public static List<String> getTimestampStandardFormat(List<LocalDateTime> timestamps) {
        List<String> output = new LinkedList<>();
        for (LocalDateTime l : timestamps)
            output.add(l.toString());
        return output;
    }

    /**
     * Gets the filesize for a remote URL
     * This method is used to ensure that WARCs are downloaded fully
     *
     * @param url URL from which to get the size
     * @return File size under URL
     */
    /**
     * Opens a (W)ARC for reading as a stream. HTTP(S) files are read with {@link ResumableHttpInputStream}, which resumes after a
     * dropped connection; any other kind of URL (file:, jar:) is opened directly.
     *
     * @param url      location of the file
     * @param options  transfer settings for HTTP(S)
     * @param listener told about retries and progress; may be null
     */
    public static InputStream openStream(URL url, ResumableHttpInputStream.Options options, ResumableHttpInputStream.Listener listener) throws IOException {
        String protocol = url.getProtocol();
        if (protocol.equals("http") || protocol.equals("https"))
            return new ResumableHttpInputStream(url, options, listener);
        return url.openStream();
    }

    public static long getFileSize(URL url) {
        URLConnection conn = null;
        try {
            conn = url.openConnection();
            if (conn instanceof HttpURLConnection) {
                ((HttpURLConnection) conn).setRequestMethod("HEAD");
            }
            return conn.getContentLengthLong();
        } catch (IOException e) {
            throw new RuntimeException(e);
        } finally {
            if (conn instanceof HttpURLConnection) {
                ((HttpURLConnection) conn).disconnect();
            }
        }
    }

    public static boolean isInteralOutlink(String url, String outlink){
        // page hosts match
        try {
            URL urlVal = new URL(url);
            URL outlinkVal = new URL(outlink);
            return urlVal.getHost().equals(outlinkVal.getHost());
        } catch (MalformedURLException e) {
            return false;
        }     
    }

}
