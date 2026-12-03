package pt.arquivo.imagesearch.indexing;

import org.apache.hadoop.conf.Configured;
import org.apache.hadoop.io.Writable;
import org.apache.hadoop.util.Tool;
import org.apache.hadoop.util.ToolRunner;

import pt.arquivo.imagesearch.indexing.data.*;
import pt.arquivo.imagesearch.indexing.data.serializers.InlinkSerializer;

import org.apache.hadoop.conf.Configuration;
import org.apache.hadoop.fs.FileSystem;
import org.apache.hadoop.fs.Path;
import org.apache.hadoop.io.LongWritable;
import org.apache.hadoop.io.NullWritable;
import org.apache.hadoop.io.Text;
import org.apache.hadoop.mapreduce.*;
import org.apache.hadoop.mapreduce.lib.input.NLineInputFormat;
import org.apache.hadoop.mapreduce.lib.output.FileOutputFormat;
import org.apache.hadoop.mapreduce.lib.output.SequenceFileOutputFormat;
import org.apache.hadoop.mapreduce.lib.output.TextOutputFormat;
import org.apache.log4j.Logger;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;

import pt.arquivo.imagesearch.indexing.processors.DocumentInformationExtractor;
import pt.arquivo.imagesearch.indexing.utils.ImageSearchIndexingUtil;
import pt.arquivo.imagesearch.indexing.utils.ResumableHttpInputStream;
import pt.arquivo.imagesearch.indexing.utils.SurtSecondarySort;
import pt.arquivo.imagesearch.indexing.utils.WARCInformationParser;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.net.MalformedURLException;
import java.net.URL;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Collection;
import java.time.Duration;
import java.time.LocalDateTime;

/**
 * Hadoop process responsible for the 1nd stage of the pipeline.
 * Takes (W)ARCs, extracts image and page metadata and generates intermediate results ready for deduplication.
 * The output is a set of intermediate files ready for the 2nd stage of Hadoop processing
 */
public class DocumentIndexerWithDupsJob extends Configured implements Tool {


    // Maximum difference between two capture dates to consider them the same for inlink matching
    public static final Duration MAX_CAPTURE_DATE_DIFFERENCE = Duration.ofDays(90);

    /**
     * Counters for the first Hadoop process that are related to images
     * <p>
     * WARCS: number of WARCS parsed
     * WARCS_DOWNLOAD_ERROR: number of WARCS that resulted in a download error
     * <p>
     * WARCS_FAILED: number of WARCs that failed processing
     * <p>
     * WARCS_FAILED_STREAM: number of WARCs that failed during stream decoding
     * <p>
     * RECORDS_READ: number of records processed from all types (pages, images and all other)
     * RECORDS_FAILED: number of records that failed processing
     * RECORD_NEXT_FAILED: number of records that failed when progressing to the next record
     * <p>
     * IMAGES_IN_WARC_TOTAL: number of images that are present in the WARC
     * IMAGES_IN_WARC_FAILED: number of images that failed processing (decoding, getting resolution, ...)
     * <p>
     * IMAGES_IN_WARC_TOO_SMALL: images that were not processed due to being too small (below 50x50 px)
     * IMAGES_IN_WARC_TOO_SMALL_BASE64: images that were not processed due to being too small in base64
     * IMAGES_IN_WARC_TOO_LARGE: images that were not processed due to being too large (area above 15000*15000)
     * IMAGES_IN_WARC_MIME_INVALID: images where the mimetype could not be detected
     * IMAGES_IN_WARC_MIME_WRONG: images where the detected mimetipe differs from the reported mimetype
     * <p>
     * IMAGES_IN_WARC_PARSED: number of images that were effectively parsed
     * IMAGES_IN_WARC_PARSED_DUP: number of images that were parsed (with duplicates from the same WARC removed)
     */
    public enum DOCUMENT_COUNTERS {
        WARCS,
        WARCS_DOWNLOAD_ERROR,
        WARCS_DOWNLOAD_RETRIES,
        MAP_FLUSHES,

        WARCS_FAILED,

        WARCS_FAILED_STREAM,
        TIKA_RECORDS_FAILED_DIGEST,

        RECORDS_READ,
        RECORDS_PREPARSING_FAILED,
        RECORDS_TIKA_EMPTY,
        RECORDS_TIKA_READ,
        RECORDS_TIKA_FAILED,
        RECORDS_TIKA_FAILED_REDIRECT,
        RECORDS_TIKA_FAILED_STATUS_CODE,
        RECORDS_TIKA_FAILED_NO_SUCH_METHOD,
        RECORDS_TIKA_PARSED_MIME,
        RECORDS_TIKA_IGNORED_MIME_DETECTED,
        RECORDS_TIKA_EMPTY_BODY,
        RECORDS_TIKA_FAILED_DECODING,
        RECORDS_TIKA_FALSE_BOM_DROPPED,
        RECORDS_TIKA_C1_CONTROLS_REMAPPED,
        RECORDS_TIKA_CONTROL_CHARS_STRIPPED,
        RECORDS_TIKA_CONTROL_REFERENCES_REPAIRED,
        RECORDS_TIKA_UNDEFINED_LATIN_BYTES_DROPPED,
        RECORDS_TIKA_SNIFFED_BINARY,
        RECORDS_TIKA_SNIFFED_CONTAINER,
        RECORDS_TIKA_SOURCE_HAS_REPLACEMENT_CHAR,
        RECORDS_TIKA_MOJIBAKE_REPAIRED,
        RECORDS_TIKA_FFFD_RESTORED,
        RECORDS_TIKA_FFFD_TOKENS_RESTORED,
        RECORDS_SKIPPED_CODE,
        RECORDS_SKIPPED_XML,
        RECORDS_SKIPPED_JSON,
        RECORDS_TIKA_PICTOGRAPHS_REPLACED,
        RECORDS_TIKA_UNMAPPED_GLYPHS_REPLACED,

        CHARSET_BOM,
        CHARSET_ASCII,
        CHARSET_UTF8_VALID,
        CHARSET_UTF8_MOSTLY,
        CHARSET_UTF8_REPAIRED, CHARSET_LATIN_REPAIRED,
        CHARSET_DECLARED_HTTP,
        CHARSET_DECLARED_META,
        CHARSET_DECLARED_LENIENT,
        CHARSET_STATISTICAL,
        CHARSET_FALLBACK,
        CHARSET_BINARY,
        
        RECORDS_PARSING_FAILED,
        RECORDS_SUCCESS,
        
        REDUCE_TOTAL_RECORDS,
        REDUCE_TOTAL_PAGES,
        REDUCE_TOTAL_INLINKS,
        REDUCE_MISSING_PAGES,
        REDUCE_NO_INLINKS,
        REDUCE_UNIQUE_PAGES,
        REDUCE_UNIQUE_INLINKS,
        REDUCE_IGNORED_INLINKS,
        REDUCE_INLINKS_NOT_READ,
        REDUCE_DOCUMENTS_AFTER_INLINKS
        
    }

    public enum STATUS_CODES {
        status1xx,
        status2xx,
        status3xx,
        status4xx,
        status5xx,
        statusOther,
        statusUnknown,
    }

    
    
    public enum OUTPUT_MODE {
        PAGES,
        INLINKS
    }

    public static class Map extends Mapper<LongWritable, Text, Text, Writable> {

        private final Logger logger = Logger.getLogger(Map.class);
        public String collection;
        DocumentInformationExtractor indexer;
        private String warcFileTempBaseDir;
        /** False only when the job extracts inlinks ({@link OUTPUT_MODE#INLINKS}), which keeps plain SURT keys. */
        private boolean secondarySort = true;
        private final ResumableHttpInputStream.Options downloadOptions = new ResumableHttpInputStream.Options();
        /** Estimated size of the documents held in memory (not heap bytes) at which the mapper writes them out. */
        static final long DEFAULT_FLUSH_THRESHOLD_BYTES = 256L * 1024 * 1024;
        

        @Override
        public void setup(Context context) {
            String logLevel = System.getenv("INDEXING_LOG_LEVEL");
            if (logLevel != null) {
                org.apache.log4j.Logger.getRootLogger().setLevel(org.apache.log4j.Level.toLevel(logLevel));
            } else {
                org.apache.log4j.Logger.getRootLogger().setLevel(org.apache.log4j.Level.ERROR);
            }
            //logger.setLevel(Level.DEBUG);
            Configuration config = context.getConfiguration();
            collection = config.get("collection");
            secondarySort = !config.getBoolean("inlinksOnly", false);
            logger.debug(collection + "_Docs/docs/");
            this.collection = config.get("collection");
            this.warcFileTempBaseDir = config.get("warcFileTempBaseDir");
            // Make dir if not exists
            File dir = new File(warcFileTempBaseDir);
            if (!dir.exists()) {
                dir.mkdirs();
            }
            // transfer settings; the defaults can be changed in the job configuration
            downloadOptions.maxFailures = config.getInt("warc.download.max.failures", downloadOptions.maxFailures);
            downloadOptions.backoffBaseMs = config.getLong("warc.download.backoff.base.ms", downloadOptions.backoffBaseMs);
            downloadOptions.backoffMaxMs = config.getLong("warc.download.backoff.max.ms", downloadOptions.backoffMaxMs);
            downloadOptions.connectTimeoutMs = config.getInt("warc.download.connect.timeout.ms", downloadOptions.connectTimeoutMs);
            downloadOptions.readTimeoutMs = config.getInt("warc.download.read.timeout.ms", downloadOptions.readTimeoutMs);
            downloadOptions.chunkBytes = config.getLong("warc.download.chunk.mb", downloadOptions.chunkBytes / (1024 * 1024)) * 1024 * 1024;
            indexer = new DocumentInformationExtractor(collection, context);
            indexer.setFlushHandler(config.getLong("warc.flush.threshold.bytes", DEFAULT_FLUSH_THRESHOLD_BYTES), () -> flush(context));
        }

        /**
         * First stage hadoop processing
         * <p>
         * Reads the (W)ARC over HTTP as a stream, resuming dropped connections, and processes it into all required metadata.
         * Entries are written into their corresponding SURT entries
         *
         * @param key     Hadoop key (not required at this stage)
         * @param value   (W)ARC url
         * @param context Hadoop context
         * @throws IOException unrecoverable errors processing (W)ARCs are thrown so that Hadoop retries it
         */
        public void map(LongWritable key, Text value, Context context) throws IOException {
            String arcURL = value.toString();
            if (!arcURL.isEmpty()) {
                logger.info("(W)ARCNAME: " + arcURL);
                context.getCounter(DOCUMENT_COUNTERS.WARCS).increment(1);

                URL url = null;
                try {
                    url = new URL(arcURL);
                } catch (MalformedURLException e) {
                    context.getCounter(DOCUMENT_COUNTERS.WARCS_FAILED).increment(1);
                    throw e;
                }
                String[] surl = url.getPath().split("/");
                String arcName = surl[surl.length - 1];

                // The (W)ARC is read as it arrives, nothing is stored locally: a dropped connection is resumed from the byte where it
                // stopped, and the task only fails (so Hadoop retries it) if the transfer cannot be completed.
                try (InputStream in = ImageSearchIndexingUtil.openStream(url, downloadOptions, new ResumableHttpInputStream.Listener() {
                    @Override
                    public void onRetry(long position, int failuresInARow, IOException cause) {
                        context.getCounter(DOCUMENT_COUNTERS.WARCS_DOWNLOAD_RETRIES).increment(1);
                    }

                    @Override
                    public void onProgress(long position) {
                        context.progress();
                    }
                })) {
                    indexer.parseRecord(arcName, in);
                } catch (UncheckedIOException e) {
                    logger.error("Error downloading WARC: " + arcURL + " " + e.getMessage(), e);
                    context.getCounter(DOCUMENT_COUNTERS.WARCS_DOWNLOAD_ERROR).increment(1);
                    throw e.getCause();
                } catch (IOException e) {
                    logger.error("Error downloading WARC: " + arcURL + " " + e.getMessage(), e);
                    context.getCounter(DOCUMENT_COUNTERS.WARCS_DOWNLOAD_ERROR).increment(1);
                    throw e;
                }
            }
        }


        /**
         * Results are written when the mapper finishes, so that fewer duplicates are sent to the next stage, and earlier only
         * when the documents held in memory reach {@code warc.flush.threshold.bytes} (see {@link #flush}), so that a very large
         * (W)ARC does not need all its documents in memory at once.
         *
         * @param context Hadoop context which will contain all the processed metadata
         * @throws IOException          error writing to Hadoop context
         * @throws InterruptedException error calling parent super.cleanup
         */
        @Override
        protected void cleanup(Context context) throws IOException, InterruptedException {
            logger.info("Cleanup");
            super.cleanup(context);
            writeEntries(context, false);
            indexer.clearEntries();
        }

        /**
         * Writes the documents held so far and forgets them. The reducer merges documents of the same content that arrive in
         * different flushes, as it does when the same page comes from different (W)ARCs. A failure to write fails the task.
         */
        private void flush(Context context) {
            context.getCounter(DOCUMENT_COUNTERS.MAP_FLUSHES).increment(1);
            writeEntries(context, true);
            indexer.clearEntries();
            context.progress();
        }

        private void writeEntries(Context context, boolean failOnError) {
            for (TextDocumentData value : indexer.getEntries().values())
                writeDocument(context, value, failOnError);
            for (TextDocumentData value : indexer.getEntriesRedirect().values())
                writeDocument(context, value, failOnError);
        }

        private void writeDocument(Context context, TextDocumentData value, boolean failOnError) {
            try {
                for (String surt : value.getSurts()) {
                    context.write(documentKey(surt), new TextDocumentDataOutlinkPair(value, null));
                }
                for (Outlink outlink : value.getOutlinks().keySet()) {
                    context.write(inlinkKey(outlink.getSurt()), new TextDocumentDataOutlinkPair(null, outlink));
                }
            } catch (IOException | InterruptedException e) {
                if (failOnError) {
                    if (e instanceof InterruptedException)
                        Thread.currentThread().interrupt();
                    throw new ImageSearchIndexingUtil.OutputWriteException("Error writing output", e);
                }
                logger.error("Error writing output", e);
            }
        }

        /** Documents and inlinks of a SURT are told apart in the key, so that the reducer receives the documents first. */
        private Text documentKey(String surt) {
            return secondarySort ? SurtSecondarySort.documentKey(surt) : new Text(surt);
        }

        private Text inlinkKey(String surt) {
            return secondarySort ? SurtSecondarySort.inlinkKey(surt) : new Text(surt);
        }
    }

    public static class Reduce extends Reducer<Text, Writable, Text, TextDocumentData> {

        private final Logger logger = Logger.getLogger(Reduce.class);
        public String collection;

        @Override
        public void setup(Reduce.Context context) {
            Configuration config = context.getConfiguration();
            collection = config.get("collection");

            this.collection = config.get("collection");
        }

        /**
         * Joins the documents of a SURT with the inlinks that point to it. The values arrive documents first (see
         * {@link SurtSecondarySort}), so each inlink is matched against the documents as it is read and then forgotten: memory
         * depends on the documents of the SURT, not on how many inlinks it has. A SURT without documents (a page that was not
         * captured but is linked from millions of pages) is skipped as soon as the first inlink shows that there are none, and the
         * inlinks are no longer read once every document has all the inlinks it can hold.
         *
         * @param key     SURT for that specific entry
         * @param values  Page and inlinks for that SURT, the pages first
         * @param context Hadoop context
         */
        public void reduce(Text key, Iterable<Writable> values, Context context) throws IOException, InterruptedException {
            try {
                join(values, counter -> context.getCounter(counter).increment(1), docData -> {
                    try {
                        context.write(new Text(docData.getDigestContent()), docData);
                    } catch (IOException | InterruptedException e) {
                        logger.error("Error writing output", e);
                    }
                });
            } catch (Exception e) {
                logger.error("Error reducing", e);
            }
        }

        /** Where the documents of a SURT go once their inlinks have been added. */
        interface DocumentSink {
            void accept(TextDocumentData document);
        }

        /**
         * The join itself, apart from Hadoop: {@code values} are the pages of a SURT followed by the inlinks that point to it.
         *
         * @param count counts one event of the job counters
         * @param out   receives each document (redirects excluded) with its inlinks
         */
        static void join(Iterable<? extends Writable> values, java.util.function.Consumer<DOCUMENT_COUNTERS> count, DocumentSink out) {
            HashMap<String, TextDocumentData> docDatas = new HashMap<>();
            boolean docsComplete = false;
            long inlinksRead = 0;

            for (Writable value : values) {
                count.accept(DOCUMENT_COUNTERS.REDUCE_TOTAL_RECORDS);
                TextDocumentDataOutlinkPair newDocdata = (TextDocumentDataOutlinkPair) value;
                if (newDocdata.getTextDocumentData() != null) {
                    TextDocumentData newDoc = new TextDocumentData(newDocdata.getTextDocumentData());
                    count.accept(DOCUMENT_COUNTERS.REDUCE_TOTAL_PAGES);
                    if (docsComplete) // cannot happen with SurtSecondarySort; counted so that a job set up without it shows
                        count.accept(DOCUMENT_COUNTERS.REDUCE_DOCUMENTS_AFTER_INLINKS);

                    if (docDatas.get(newDoc.getDigestContent()) == null) {
                        docDatas.put(newDoc.getDigestContent(), newDoc);
                    } else {
                        TextDocumentData docData = docDatas.get(newDoc.getDigestContent());
                        // merge returns the document with the earliest capture, which is not always the first argument:
                        // keep the result, or what the other document brought is lost
                        docDatas.put(newDoc.getDigestContent(), TextDocumentData.merge(docData, newDoc));
                    }
                }
                if (newDocdata.getOutlink() == null)
                    continue;

                Outlink inlink = (Outlink) newDocdata.getOutlink();
                count.accept(DOCUMENT_COUNTERS.REDUCE_TOTAL_INLINKS);
                if (!docsComplete) {
                    // the documents come first, so the first inlink means that all of them have been read
                    docsComplete = true;
                    if (docDatas.isEmpty()) {
                        count.accept(DOCUMENT_COUNTERS.REDUCE_MISSING_PAGES);
                        return;
                    }
                    count.accept(DOCUMENT_COUNTERS.REDUCE_UNIQUE_PAGES);
                }

                inlinksRead++;
                count.accept(DOCUMENT_COUNTERS.REDUCE_UNIQUE_INLINKS);
                boolean matched = false;
                for (TextDocumentData docData : docDatas.values()) {
                    // add inlink to docData if inlink start date is before 30 days of docData start date,
                    // between the start and end date of the document or 30 days after the end date of the document
                    if (docData.getTimestamp().compareTo(inlink.getCaptureDateStart().minus(MAX_CAPTURE_DATE_DIFFERENCE)) >= 0 &&
                            docData.getTimestamp().compareTo(inlink.getCaptureDateEnd().plus(MAX_CAPTURE_DATE_DIFFERENCE)) <= 0) {
                        docData.addInlink(inlink);
                        matched = true;
                    }
                }
                if (!matched)
                    count.accept(DOCUMENT_COUNTERS.REDUCE_IGNORED_INLINKS);
                if (inlinksRead % 1000 == 0 && allInlinksHeld(docDatas)) {
                    count.accept(DOCUMENT_COUNTERS.REDUCE_INLINKS_NOT_READ);
                    break;
                }
            }

            if (docDatas.isEmpty()) {
                count.accept(DOCUMENT_COUNTERS.REDUCE_MISSING_PAGES);
                return;
            }
            if (!docsComplete)
                count.accept(DOCUMENT_COUNTERS.REDUCE_UNIQUE_PAGES);

            for (TextDocumentData docData : docDatas.values()) {
                if (docData.isRedirect())
                    continue;
                out.accept(docData);
            }
        }

        /** True when no document can take another inlink, internal or external. */
        private static boolean allInlinksHeld(HashMap<String, TextDocumentData> docDatas) {
            for (TextDocumentData docData : docDatas.values())
                if (docData.getInlinksInternal().size() <= TextDocumentData.MAX_INLINKS_INTERNAL
                        || docData.getInlinksExternal().size() <= TextDocumentData.MAX_INLINKS_EXTERNAL)
                    return false;
            return true;
        }
    }

    public static class ReduceInlinks extends Reducer<Text, Writable, NullWritable, Text> {

        private final Logger logger = Logger.getLogger(Reduce.class);
        public String collection;

        @Override
        public void setup(ReduceInlinks.Context context) {
            Configuration config = context.getConfiguration();
            collection = config.get("collection");

            this.collection = config.get("collection");
        }


        public void reduce(Text key, Iterable<Writable> values, Context context) throws IOException, InterruptedException {
            try {
                HashMap<Inlink,Inlink> inlinksInternal = new HashMap<>();
                HashMap<Inlink,Inlink> inlinksExternal = new HashMap<>();
                boolean wasCaptured = false;
                LocalDateTime captureDateStart = null;

                for (Writable value: values) {
                    context.getCounter(DOCUMENT_COUNTERS.REDUCE_TOTAL_RECORDS).increment(1);
                    TextDocumentDataOutlinkPair newDocdata = (TextDocumentDataOutlinkPair) value;
                    if (newDocdata.getOutlink() != null) {
                        Outlink outlink = (Outlink) newDocdata.getOutlink();
                        Inlink inlink = new Inlink(outlink);
                        boolean isInternal = WARCInformationParser.isInternal(key.toString(), outlink.getSource());
                        if (isInternal){

                            if (inlinksInternal.containsKey(inlink)) {
                                Inlink existingInlink = inlinksInternal.get(inlink);
                                if (existingInlink.getCaptureDateStart().compareTo(inlink.getCaptureDateStart()) > 0) {
                                    inlink.incrementCount(existingInlink.getCount());
                                    inlinksInternal.put(inlink, inlink);
                                } else {
                                    existingInlink.incrementCount(inlink.getCount());
                                }
                            } else if (inlinksInternal.size() < TextDocumentData.MAX_INLINKS_INTERNAL) {
                                inlinksInternal.put(inlink, inlink);   
                            }
                        } else {
                            if (inlinksExternal.containsKey(inlink)) {
                                Inlink existingInlink = inlinksExternal.get(inlink);
                                if (existingInlink.getCaptureDateStart().compareTo(inlink.getCaptureDateStart()) > 0) {
                                    inlink.incrementCount(existingInlink.getCount());
                                    inlinksExternal.put(inlink, inlink);
                                } else {
                                    existingInlink.incrementCount(inlink.getCount());
                                }
                            } else if (inlinksExternal.size() < TextDocumentData.MAX_INLINKS_EXTERNAL) {
                                inlinksExternal.put(inlink, inlink);
                            }
                        }
                        
                    } else if (newDocdata.getTextDocumentData() != null) {
                        wasCaptured = true;
                        captureDateStart = ((TextDocumentData) newDocdata.getTextDocumentData()).getTimestamp();
                    }
                }

                if (!wasCaptured) {
                    context.getCounter(DOCUMENT_COUNTERS.REDUCE_MISSING_PAGES).increment(1);
                    return;
                }

                if (inlinksInternal.size()+inlinksExternal.size() == 0) {
                    context.getCounter(DOCUMENT_COUNTERS.REDUCE_NO_INLINKS).increment(1);
                    return;
                }

                context.getCounter(DOCUMENT_COUNTERS.REDUCE_UNIQUE_INLINKS).increment(1);

                exportInlinksToJson(context, key.toString(), wasCaptured, inlinksInternal.values(), inlinksExternal.values(), captureDateStart);
            } catch (Exception e) {
                logger.error("Error reducing", e);
            }
        }

        private void exportInlinksToJson(Reducer<Text,Writable,NullWritable,Text>.Context context, String target, boolean wasCaptured, Collection<Inlink> inlinksInternal, Collection<Inlink> inlinksExternal, LocalDateTime captureDateStart) {
            Gson gson = new GsonBuilder()
                    .registerTypeAdapter(InlinkSerializer.SetInlink.class, new InlinkSerializer())
                    .disableHtmlEscaping()
                    .serializeNulls()
                    .create();
            
            try {
                context.write(NullWritable.get(), new Text(gson.toJson(new InlinkSerializer.SetInlink(target, wasCaptured, inlinksInternal, inlinksExternal, captureDateStart))));
            } catch (IOException | InterruptedException e) {
                logger.error(e.getMessage());
            }
        }
    }



    /**
     * Class entry point, process all (W)ARCs and output intermediary non-deduplicated results ready for the next Hadoop stage
     *
     * @param args: args[0]: HDFS file with (W)ARC file list, args[1]: collection name, args[2]: (W)ARC files per map, args[3]: number of reduces, args[4]: are (W)ARCs in HDFS (true, false), (optional) args[5]: output HDFS dir
     * @return 0 if successful, 1 otherwise
     * @throws Exception crash if there is an error getting required files from HDFS
     */
    @Override
    public int run(String[] args) throws Exception {
        String logLevel = System.getenv("INDEXING_LOG_LEVEL");
        if (logLevel != null) {
            org.apache.log4j.Logger.getRootLogger().setLevel(org.apache.log4j.Level.toLevel(logLevel));
        } else {
            org.apache.log4j.Logger.getRootLogger().setLevel(org.apache.log4j.Level.ERROR);
        }

        assert args.length >= 1 : "Missing hdfs file with all arcs path argument";
        String hdfsArcsPath = args[0];

        assert args.length >= 2 : "Missing collection name argument";
        String collection = args[1];
        

        assert args.length >= 3 : "Missing number of warcs per map";
        int linesPerMap = Integer.parseInt(args[2]);

        assert args.length >= 4 : "Missing number of reduces";
        int reducesCount = Integer.parseInt(args[3]);

        assert args.length >= 5 : "Missing output dir";
        String outputDir = args[4];

        assert args.length >= 6 : "Missing warcFileTempBaseDir";
        String warcFileTempBaseDir = args[5];

        OUTPUT_MODE outputMode = OUTPUT_MODE.PAGES;
        if (args.length >= 7) {
            outputMode = OUTPUT_MODE.valueOf(args[6]);
        }

        // the configuration the job was started with (generic options, settings such as warc.flush.threshold.bytes)
        Configuration conf = getConf() == null ? new Configuration() : new Configuration(getConf());
        conf.set("collection", collection);
        conf.set("warcFileTempBaseDir", warcFileTempBaseDir);

        Job job = Job.getInstance(conf);

        job.setJarByClass(DocumentIndexerWithDupsJob.class);

        job.setMapperClass(DocumentIndexerWithDupsJob.Map.class);
        job.setInputFormatClass(NLineInputFormat.class);
        NLineInputFormat.addInputPath(job, new Path(hdfsArcsPath));
        job.getConfiguration().setInt("mapreduce.input.lineinputformat.linespermap", linesPerMap);
        job.getConfiguration().setBoolean("inlinksOnly", outputMode == OUTPUT_MODE.INLINKS);

        job.setMapOutputKeyClass(Text.class);
        job.setMapOutputValueClass(TextDocumentDataOutlinkPair.class);

        String jobName;
        if (outputMode == OUTPUT_MODE.PAGES) {
            job.setReducerClass(DocumentIndexerWithDupsJob.Reduce.class);
            // documents before inlinks within a SURT, see SurtSecondarySort
            job.setPartitionerClass(SurtSecondarySort.SurtPartitioner.class);
            job.setGroupingComparatorClass(SurtSecondarySort.SurtGroupingComparator.class);
            job.setOutputKeyClass(Text.class);
            job.setOutputValueClass(TextDocumentData.class);
            job.setOutputFormatClass(SequenceFileOutputFormat.class);
            jobName = collection + "_DocumentIndexerWithDups";
        } else { // if (outputMode == OUTPUT_MODE.INLINKS) {
            job.setReducerClass(DocumentIndexerWithDupsJob.ReduceInlinks.class);
            job.setOutputKeyClass(NullWritable.class);
            job.setOutputValueClass(Text.class);
            job.setOutputFormatClass(TextOutputFormat.class);
            jobName = collection + "_InlinkExtractor";
            //job.getConfiguration().setFloat("mapreduce.job.reduce.slowstart.completedmaps", 1);
        }
        job.setJobName(jobName);

        //job.getConfiguration().setInt("mapreduce.job.running.map.limit", 80);

        // sometimes, jobs can fail for recoverable reasons (errors getting WARC from document server
        // by setting the retry amount to 6, we ensure that only Maps from unusable WARCs fail processing
        job.getConfiguration().setInt("mapreduce.map.maxattempts", 6);
        job.getConfiguration().setInt("mapreduce.reduce.shuffle.parallelcopies", 10);

        // increased timeout ensure that even the most complex and largest (W)ARCS are processed
        job.getConfiguration().setInt("mapreduce.task.timeout", 5400000);

        job.setNumReduceTasks(reducesCount);

        FileOutputFormat.setOutputPath(job, new Path(outputDir));

        FileSystem hdfs = FileSystem.get(conf);
        if (hdfs.exists(new Path(outputDir)))
            hdfs.delete(new Path(outputDir), true);

        return job.waitForCompletion(true) ? 0 : 1;
    }

    public static void main(String[] args) throws Exception {
        int exitCode = ToolRunner.run(new DocumentIndexerWithDupsJob(), args);
        System.exit(exitCode);
    }
}