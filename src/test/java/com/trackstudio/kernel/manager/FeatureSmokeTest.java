package com.trackstudio.kernel.manager;

import com.trackstudio.tools.HibernateUtil;
import org.apache.lucene.analysis.standard.StandardAnalyzer;
import org.apache.lucene.document.Document;
import org.apache.lucene.document.Field;
import org.apache.lucene.document.StringField;
import org.apache.lucene.index.DirectoryReader;
import org.apache.lucene.index.IndexWriter;
import org.apache.lucene.index.IndexWriterConfig;
import org.apache.lucene.store.Directory;
import org.apache.lucene.store.NIOFSDirectory;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;

import static org.junit.Assert.*;

public class FeatureSmokeTest {

    @Rule
    public TemporaryFolder folder = new TemporaryFolder();

    @Test
    public void indexingContextRespectsFeatureFlag() {

        boolean enabled = Boolean.getBoolean(
                "trackstudio.experimental.indexAutoFlushFix");

        boolean expected = Boolean.parseBoolean(
                System.getProperty(
                    "trackstudio.test.expectedIndexAutoFlushFix",
                    "false"));

        assertEquals(
                "Experimental feature flag mismatch",
                expected, enabled);

        System.out.println(
                "EXPECTED_EXPERIMENTAL_FLAG=" + expected);

        System.out.println(
                "OBSERVED_EXPERIMENTAL_FLAG=" + enabled);

        assertFalse(HibernateUtil.isInitialTaskIndexing());

        HibernateUtil.beginInitialTaskIndexing();

        try {
            assertEquals(
                    enabled,
                    HibernateUtil.isInitialTaskIndexing());
        } finally {
            HibernateUtil.endInitialTaskIndexing();
        }

        assertFalse(HibernateUtil.isInitialTaskIndexing());
    }

    @Test
    public void indexingContextIsThreadLocal()
            throws InterruptedException {

        AtomicBoolean otherThreadState =
                new AtomicBoolean(true);

        HibernateUtil.beginInitialTaskIndexing();

        try {
            Thread worker = new Thread(() ->
                    otherThreadState.set(
                            HibernateUtil.isInitialTaskIndexing()));

            worker.start();
            worker.join(5000);

            assertFalse(worker.isAlive());
            assertFalse(otherThreadState.get());

        } finally {
            HibernateUtil.endInitialTaskIndexing();
        }

        assertFalse(HibernateUtil.isInitialTaskIndexing());
    }

    @Test
    public void experimentalWriteGuard()
            throws Exception {

        Method guard = HibernateUtil.class
                .getDeclaredMethod("rejectIndexingWrite");

        guard.setAccessible(true);

        // Outside indexing scope, the guard must allow execution.
        guard.invoke(null);

        HibernateUtil.beginInitialTaskIndexing();

        try {
            boolean enabled = Boolean.getBoolean(
                    "trackstudio.experimental.indexAutoFlushFix");

            try {
                guard.invoke(null);

                if (enabled) {
                    fail("Expected indexing write rejection");
                }

            } catch (InvocationTargetException e) {
                assertTrue(enabled);
                assertTrue(e.getCause()
                        instanceof IllegalStateException);
            }

        } finally {
            HibernateUtil.endInitialTaskIndexing();
        }

        guard.invoke(null);
    }

    private Set<String> documentIds(
            DirectoryReader reader) throws Exception {

        Set<String> ids = new HashSet<>();

        // These test indexes contain no deleted documents.
        assertEquals(reader.numDocs(), reader.maxDoc());

        for (int i = 0; i < reader.maxDoc(); i++) {
            ids.add(reader.document(i).get("id"));
        }

        return ids;
    }

    private Document document(String id) {
        Document doc = new Document();
        doc.add(new StringField(
                "id", id, Field.Store.YES));
        return doc;
    }

    private IndexWriterConfig configuration(
            StandardAnalyzer analyzer,
            IndexWriterConfig.OpenMode mode) {

        return new IndexWriterConfig(analyzer)
                .setOpenMode(mode);
    }

    @Test
    public void luceneCreateAppendAndRollback()
            throws Exception {

        try (StandardAnalyzer analyzer =
                     new StandardAnalyzer();
             Directory directory = NIOFSDirectory.open(
                     folder.newFolder().toPath())) {

            try (IndexWriter writer = new IndexWriter(
                    directory,
                    configuration(analyzer,
                            IndexWriterConfig.OpenMode.CREATE))) {

                writer.addDocument(document("1"));
                writer.addDocument(document("2"));
                writer.commit();
            }

            try (DirectoryReader reader =
                         DirectoryReader.open(directory)) {

                assertEquals(2, reader.numDocs());
                assertEquals(
                        new HashSet<>(Arrays.asList("1", "2")),
                        documentIds(reader));
            }

            IndexWriter appendWriter = new IndexWriter(
                    directory,
                    configuration(analyzer,
                            IndexWriterConfig.OpenMode.APPEND));

            try {
                appendWriter.addDocument(document("3"));
            } finally {
                appendWriter.rollback();
            }

            try (DirectoryReader reader =
                         DirectoryReader.open(directory)) {

                assertEquals(2, reader.numDocs());
                assertEquals(
                        new HashSet<>(Arrays.asList("1", "2")),
                        documentIds(reader));
            }
        }
    }

    @Test
    public void luceneRebuildDoesNotDuplicateDocuments()
            throws Exception {

        try (StandardAnalyzer analyzer =
                     new StandardAnalyzer();
             Directory directory = NIOFSDirectory.open(
                     folder.newFolder().toPath())) {

            try (IndexWriter writer = new IndexWriter(
                    directory,
                    configuration(analyzer,
                            IndexWriterConfig.OpenMode.CREATE))) {

                writer.addDocument(document("old"));
                writer.commit();
            }

            try (IndexWriter writer = new IndexWriter(
                    directory,
                    configuration(analyzer,
                            IndexWriterConfig.OpenMode.CREATE))) {

                writer.addDocument(document("new-1"));
                writer.addDocument(document("new-2"));
                writer.commit();
            }

            try (DirectoryReader reader =
                         DirectoryReader.open(directory)) {

                assertEquals(2, reader.numDocs());
                assertEquals(
                        new HashSet<>(
                            Arrays.asList("new-1", "new-2")),
                        documentIds(reader));
            }
        }
    }
}
