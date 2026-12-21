/*
 * (c) Kitodo. Key to digital objects e. V. <contact@kitodo.org>
 *
 * This file is part of the Kitodo project.
 *
 * It is licensed under GNU General Public License version 3 or later.
 *
 * For the full copyright and license information, please read the
 * GPL3-License.txt file that was distributed with this source code.
 */

package org.kitodo.production.services.dataeditor;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.core.JsonProcessingException;

import java.io.File;
import java.io.InputStream;
import java.net.URI;
import java.nio.file.Paths;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.kitodo.MockDatabase;
import org.kitodo.SecurityTestUtils;
import org.kitodo.api.MdSec;
import org.kitodo.api.Metadata;
import org.kitodo.api.MetadataEntry;
import org.kitodo.api.dataeditor.rulesetmanagement.RulesetManagementInterface;
import org.kitodo.api.dataformat.LogicalDivision;
import org.kitodo.api.dataformat.PhysicalDivision;
import org.kitodo.api.dataformat.Workpiece;
import org.kitodo.constants.StringConstants;
import org.kitodo.data.database.beans.Process;
import org.kitodo.data.database.beans.User;
import org.kitodo.exceptions.StructuringImportException;
import org.kitodo.production.helper.Helper;
import org.kitodo.production.services.ServiceManager;
import org.kitodo.test.utils.ProcessTestUtils;

/**
 * Integration tests for importing a JSON structuring proposal into a workpiece.
 *
 * <p>The METS fixture contains physical page structures with media file
 * references only; the image files themselves are not required.
 *
 */
public class StructuringImportServiceIT {

    private static final String TEST_PROCESS_TITLE = "StructuringImportServiceITProcess";
    private static final String TEST_METADATA_FILE = "testStructuringMeta.xml";
    private static final String TEST_PROPOSAL_DIRECTORY = "src/test/resources/structuring";
    private static final String TEST_RULESET = "src/test/resources/rulesets/ruleset_structuring.xml";
    private static final String RULESET_FILE = "ruleset_structuring.xml";

    private static int rulesetId = -1;
    private int testProcessId = -1;
    private Process process;
    private URI metadataFileUri;
    private Workpiece workpiece;
    private RulesetManagementInterface ruleset;

    /**
     * Starts the test index and inserts the base database fixtures.
     */
    @BeforeAll
    public static void prepareDatabase() throws Exception {
        MockDatabase.startNode();
        MockDatabase.insertProcessesFull();
        rulesetId = MockDatabase.insertRuleset("Structuring", RULESET_FILE, 1);
        User userOne = ServiceManager.getUserService().getById(1);
        SecurityTestUtils.addUserDataToSecurityContext(userOne, 1);
    }

    /**
     * Stops the test index and cleans the database.
     */
    @AfterAll
    public static void cleanDatabase() throws Exception {
        MockDatabase.stopNode();
        MockDatabase.cleanDatabase();
    }

    /**
     * Creates a test process and loads its METS file and ruleset.
     */
    @BeforeEach
    public void setUpTestProcess() throws Exception {
        testProcessId = MockDatabase.insertTestProcess(TEST_PROCESS_TITLE, 1, 1, rulesetId);
        ProcessTestUtils.copyTestMetadataFile(testProcessId, TEST_METADATA_FILE);

        process = ServiceManager.getProcessService().getById(testProcessId);
        metadataFileUri = ServiceManager.getProcessService().getMetadataFileUri(process);
        workpiece = ServiceManager.getMetsService().loadWorkpiece(metadataFileUri);
        ruleset = ServiceManager.getRulesetManagementService().getRulesetManagement();
        ruleset.load(new File(TEST_RULESET));
    }

    /**
     * Removes the test process and its files.
     */
    @AfterEach
    public void removeTestProcess() throws Exception {
        if (testProcessId > 0) {
            ProcessTestUtils.removeTestProcess(testProcessId);
            testProcessId = -1;
        }
    }

    @Test
    public void shouldImportProposalAndPersistToMets() throws Exception {
        assertEquals(2, importProposal("pre_structure.json"));
        assertImportedStructure(workpiece);

        ServiceManager.getMetsService().saveWorkpiece(workpiece, metadataFileUri);
        Workpiece reloaded = ServiceManager.getMetsService().loadWorkpiece(metadataFileUri);
        assertImportedStructure(reloaded);
    }

    @Test
    public void shouldAssignPagesToLastStructureOnSharedStartPage() throws Exception {
        assertEquals(4, importProposal("pre_structure_same_page.json"));

        List<LogicalDivision> children = workpiece.getLogicalStructure().getChildren();
        assertEquals(4, children.size());
        assertTrue(children.get(0).getViews().isEmpty());
        assertTrue(children.get(1).getViews().isEmpty());
        assertViews(children.get(2), List.of(1, 2));
        assertViews(children.get(3), List.of(3, 4, 5));
    }

    @Test
    public void shouldRejectInvalidProposalWithoutChangingWorkpiece() {
        LogicalDivision root = workpiece.getLogicalStructure();
        Set<Metadata> originalMetadata = new HashSet<>(root.getMetadata());

        assertThrows(JsonProcessingException.class, () -> importProposal("invalid_malformed.json"));
        assertWorkpieceUnchanged(workpiece, originalMetadata);

        Map<String, String> proposals = Map.of(
            "invalid_schema.json", Helper.getTranslation("dataEditor.structuringImport.unsupportedSchema"),
            "invalid_page.json", Helper.getTranslation("dataEditor.structuringImport.pageNotFound", "99"),
            "invalid_type.json",
                Helper.getTranslation("dataEditor.structuringImport.typeNotAllowed", "Volume", "Monograph", "01"),
            "invalid_metadata.json",
                Helper.getTranslation("dataEditor.structuringImport.metadataNotAllowed", "UnknownMetadata", "Chapter", "01"));

        for (Map.Entry<String, String> proposal : proposals.entrySet()) {
            StructuringImportException exception = assertThrows(StructuringImportException.class,
                () -> importProposal(proposal.getKey()), "Proposal should be rejected: " + proposal.getKey());
            assertEquals(proposal.getValue(), exception.getMessage());
            assertWorkpieceUnchanged(workpiece, originalMetadata);
        }
    }

    private int importProposal(String proposalFileName) throws Exception {
        URI proposalUri = Paths.get(TEST_PROPOSAL_DIRECTORY, proposalFileName).toUri();
        try (InputStream input = ServiceManager.getFileService().read(proposalUri)) {
            return ServiceManager.getStructuringImportService().importStructure(workpiece, process, input, ruleset,
                StringConstants.EDIT, Locale.LanguageRange.parse("de, en"));
        }
    }

    private static void assertWorkpieceUnchanged(Workpiece importedWorkpiece, Set<Metadata> originalMetadata) {
        LogicalDivision root = importedWorkpiece.getLogicalStructure();
        assertEquals("Monograph", root.getType());
        assertEquals(originalMetadata, root.getMetadata());
        assertTrue(root.getChildren().isEmpty());
        assertTrue(root.getViews().isEmpty());
        for (PhysicalDivision page : importedWorkpiece.getAllPhysicalDivisionChildrenFilteredByTypes(
                PhysicalDivision.TYPES)) {
            assertTrue(page.getLogicalDivisions().isEmpty());
        }
    }

    private static void assertImportedStructure(Workpiece importedWorkpiece) {
        LogicalDivision root = importedWorkpiece.getLogicalStructure();
        List<LogicalDivision> children = root.getChildren();
        assertEquals(2, children.size());
        assertTrue(root.getViews().isEmpty());

        LogicalDivision first = children.getFirst();
        assertEquals("Chapter", first.getType());
        assertEquals("First chapter", first.getLabel());
        assertEquals(1, first.getOrder());
        assertViews(first, List.of(1, 2));
        assertMetadata(first, "TitleDocMain", "First chapter title");

        LogicalDivision second = children.get(1);
        assertEquals("Chapter", second.getType());
        assertEquals("Second chapter", second.getLabel());
        assertEquals(3, second.getOrder());
        assertViews(second, List.of(3, 4, 5));
        assertTrue(second.getMetadata().isEmpty());

        assertPageAssignments(importedWorkpiece, first, second);
    }

    private static void assertViews(LogicalDivision division, List<Integer> expectedOrders) {
        assertEquals(expectedOrders,
            division.getViews().stream()
                .map(view -> view.getPhysicalDivision().getOrder())
                .toList());
    }

    private static void assertMetadata(LogicalDivision division, String key, String value) {
        MetadataEntry metadata = division.getMetadata().stream()
                .filter(MetadataEntry.class::isInstance)
                .map(MetadataEntry.class::cast)
                .filter(entry -> key.equals(entry.getKey()))
                .findFirst()
                .orElseThrow(() -> new AssertionError("Missing metadata " + key));
        assertEquals(value, metadata.getValue());
        assertEquals(MdSec.DMD_SEC, metadata.getDomain());
    }

    private static void assertPageAssignments(Workpiece importedWorkpiece, LogicalDivision first,
                                               LogicalDivision second) {
        List<PhysicalDivision> pages = importedWorkpiece.getAllPhysicalDivisionChildrenFilteredByTypes(
            PhysicalDivision.TYPES);
        assertEquals(5, pages.size());
        for (PhysicalDivision page : pages) {
            LogicalDivision expected = page.getOrder() <= 2 ? first : second;
            assertEquals(1, page.getLogicalDivisions().size());
            assertSame(expected, page.getLogicalDivisions().getFirst());
        }
    }
}
