package com.knowledgepixels.registry.readonly;

import com.knowledgepixels.registry.store.RegistryMeta;
import com.knowledgepixels.registry.store.SparqlRegistryStore;
import com.knowledgepixels.registry.utils.ReadOnlyFixtures;
import org.eclipse.rdf4j.model.Model;
import org.eclipse.rdf4j.model.Statement;
import org.eclipse.rdf4j.model.impl.LinkedHashModel;
import org.eclipse.rdf4j.model.impl.SimpleValueFactory;
import org.junit.jupiter.api.Test;
import org.nanopub.Nanopub;

import java.util.Date;
import java.util.List;

import static com.knowledgepixels.registry.utils.ReadOnlyFixtures.*;
import static org.junit.jupiter.api.Assertions.*;

class ValidateTest {

    private static Model model() throws Exception {
        Nanopub intro = intro(KEY1, ALICE, "Alice", new Date());
        Nanopub a = simple(KEY1, "a", TYPE_A);
        Nanopub b = superseding(KEY1, a, TYPE_B);
        Nanopub c = simple(KEY2, "c", TYPE_A);
        return build(options(2), List.of(intro, a, b, c));
    }

    @Test
    void cleanBuildPasses() throws Exception {
        try (SparqlRegistryStore store = new SparqlRegistryStore(repository(model()), 0)) {
            ValidationReport report = Validate.run(store, 1);
            assertTrue(report.ok(), report.toString());
            assertEquals(4L, report.counts().get("nanopubs verified"));
            assertEquals(4L, report.counts().get("content graphs compared"));
            assertTrue(report.counts().get("list entries") > 4);
            assertEquals(1L, report.counts().get("trust state snapshots"));
        }
    }

    /**
     * The same model with one property of the registry root replaced, or left out if the
     * value is null.
     */
    private static Model withRootProperty(Model m, org.eclipse.rdf4j.model.IRI property, String value) {
        Model changed = new LinkedHashModel();
        for (Statement st : m) {
            if (RegistryMeta.REGISTRY.equals(st.getSubject()) && property.equals(st.getPredicate())) {
                if (value != null) {
                    changed.add(st.getSubject(), property, SimpleValueFactory.getInstance().createLiteral(value), st.getContext());
                }
            } else {
                changed.add(st);
            }
        }
        return changed;
    }

    @Test
    void wrongStoreChecksumIsReported() throws Exception {
        Model m = withRootProperty(model(), RegistryMeta.STORE_CHECKSUM, org.nanopub.NanopubUtils.INIT_CHECKSUM);
        try (SparqlRegistryStore store = new SparqlRegistryStore(repository(m), 0)) {
            ValidationReport report = Validate.run(store, 1);
            assertFalse(report.ok());
            assertTrue(report.failures().stream().anyMatch(f -> f.startsWith("store checksum")), report.toString());
        }
    }

    @Test
    void fileWithoutStoreChecksumIsReported() throws Exception {
        Model m = withRootProperty(model(), RegistryMeta.STORE_CHECKSUM, null);
        try (SparqlRegistryStore store = new SparqlRegistryStore(repository(m), 0)) {
            ValidationReport report = Validate.run(store, 1);
            assertFalse(report.ok());
            assertTrue(report.failures().stream().anyMatch(f -> f.contains("announces no store checksum")), report.toString());
        }
    }

    @Test
    void tamperedChecksumAndBlobAreReported() throws Exception {
        Nanopub intro = intro(KEY1, ALICE, "Alice", new Date());
        Nanopub a = simple(KEY1, "a", TYPE_A);
        Nanopub b = superseding(KEY1, a, TYPE_B);
        Model m = build(options(2), List.of(intro, a, b));
        String acA = net.trustyuri.TrustyUriUtils.getArtifactCode(a.getUri().stringValue());
        Model tampered = new LinkedHashModel();
        var vf = SimpleValueFactory.getInstance();
        boolean checksumChanged = false;
        for (Statement st : m) {
            if (!checksumChanged && RegistryMeta.CHECKSUM.equals(st.getPredicate())) {
                // breaks the chain at this entry (a lookup of the bogus value still finds it)
                tampered.add(st.getSubject(), st.getPredicate(), vf.createLiteral("bogus"), st.getContext());
                checksumChanged = true;
            } else if (RegistryMeta.TRIG.equals(st.getPredicate()) && st.getSubject().equals(RegistryMeta.npNode(acA))) {
                // content no longer matches the artifact code, and differs from the Jelly
                tampered.add(st.getSubject(), st.getPredicate(), vf.createLiteral(st.getObject().stringValue().replace("\"a\"", "\"A\"")), st.getContext());
            } else {
                tampered.add(st);
            }
        }
        try (SparqlRegistryStore store = new SparqlRegistryStore(repository(tampered), 0)) {
            ValidationReport report = Validate.run(store, 1);
            assertFalse(report.ok());
            assertTrue(report.failures().stream().anyMatch(f -> f.contains("checksum chain broken")), report.toString());
            assertTrue(report.failures().stream().anyMatch(f -> f.contains("does not verify")), report.toString());
            assertTrue(report.failures().stream().anyMatch(f -> f.contains("Jelly and TriG differ")), report.toString());
            assertTrue(report.failures().stream().anyMatch(f -> f.contains("content quads differ")), report.toString());
        }
    }

    /**
     * With a sample, every list is still walked in full, so that its checksum chain and the
     * store checksum are recomputed over all nanopubs. Only the nanopubs whose content is
     * verified and the entries that are looked up by their checksum get fewer.
     */
    @Test
    void aSampleStillWalksEveryList() throws Exception {
        try (SparqlRegistryStore store = new SparqlRegistryStore(repository(model()), 0)) {
            ValidationReport all = Validate.run(store, 1);
            ValidationReport sampled = Validate.run(store, 1000);
            assertTrue(sampled.ok(), sampled.toString());
            assertEquals(all.counts().get("list entries"), sampled.counts().get("list entries"));
            assertEquals(all.counts().get("list entries"), all.counts().get("list entries looked up"));
            assertEquals(all.counts().get("lists"), sampled.counts().get("list entries looked up"), "the first entry of each list");
            assertEquals(1L, sampled.counts().get("nanopubs verified"));
        }
        // A chain that is broken at an entry the sample does not look up is found all the same.
        Model m = model();
        Model tampered = new LinkedHashModel();
        Statement last = null;
        for (Statement st : m) {
            if (RegistryMeta.CHECKSUM.equals(st.getPredicate())) {
                last = st;
            }
        }
        assertNotNull(last);
        for (Statement st : m) {
            if (st.equals(last)) {
                tampered.add(st.getSubject(), st.getPredicate(), SimpleValueFactory.getInstance().createLiteral("bogus"), st.getContext());
            } else {
                tampered.add(st);
            }
        }
        try (SparqlRegistryStore store = new SparqlRegistryStore(repository(tampered), 0)) {
            ValidationReport report = Validate.run(store, 1000);
            assertTrue(report.failures().stream().anyMatch(f -> f.contains("checksum chain broken")), report.toString());
        }
    }

    /**
     * A nanopub without its record, or without one of its blobs, is reported whatever the
     * sample: the first shows as a gap in the lists it is on, the second in the count of blobs.
     */
    @Test
    void aMissingRecordOrBlobIsReportedWhateverTheSample() throws Exception {
        Nanopub intro = intro(KEY1, ALICE, "Alice", new Date());
        Nanopub a = simple(KEY1, "a", TYPE_A);
        Nanopub b = simple(KEY1, "b", TYPE_A);
        Model m = build(options(2), List.of(intro, a, b));
        var nodeOfB = RegistryMeta.npNode(net.trustyuri.TrustyUriUtils.getArtifactCode(b.getUri().stringValue()));

        Model withoutRecord = new LinkedHashModel();
        Model withoutBlob = new LinkedHashModel();
        for (Statement st : m) {
            boolean ofB = st.getSubject().equals(nodeOfB);
            if (!(ofB && RegistryMeta.NANOPUB.equals(st.getPredicate()))) {
                withoutRecord.add(st);
            }
            if (!(ofB && RegistryMeta.JELLY.equals(st.getPredicate()))) {
                withoutBlob.add(st);
            }
        }
        assertEquals(m.size() - 1, withoutRecord.size());
        assertEquals(m.size() - 1, withoutBlob.size());
        try (SparqlRegistryStore store = new SparqlRegistryStore(repository(withoutRecord), 0)) {
            ValidationReport report = Validate.run(store, 1000);
            assertTrue(report.failures().stream().anyMatch(f -> f.contains("its nanopub has no record") || f.contains("but the last position is")), report.toString());
        }
        try (SparqlRegistryStore store = new SparqlRegistryStore(repository(withoutBlob), 0)) {
            ValidationReport report = Validate.run(store, 1000);
            assertTrue(report.failures().stream().anyMatch(f -> f.contains("have a jelly blob")), report.toString());
        }
    }

}
