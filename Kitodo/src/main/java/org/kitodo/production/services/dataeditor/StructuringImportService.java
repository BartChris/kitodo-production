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

import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.cfg.CoercionAction;
import com.fasterxml.jackson.databind.cfg.CoercionInputShape;
import com.fasterxml.jackson.databind.type.LogicalType;

import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

import org.apache.commons.lang3.StringUtils;
import org.kitodo.api.MdSec;
import org.kitodo.api.MetadataEntry;
import org.kitodo.api.dataeditor.rulesetmanagement.MetadataViewInterface;
import org.kitodo.api.dataeditor.rulesetmanagement.RulesetManagementInterface;
import org.kitodo.api.dataeditor.rulesetmanagement.StructuralElementViewInterface;
import org.kitodo.api.dataformat.LogicalDivision;
import org.kitodo.api.dataformat.PhysicalDivision;
import org.kitodo.api.dataformat.View;
import org.kitodo.api.dataformat.Workpiece;
import org.kitodo.data.database.beans.Process;
import org.kitodo.exceptions.StructuringImportException;
import org.kitodo.production.helper.Helper;
import org.kitodo.production.services.data.FolderService;

/**
 * Imports a flat JSON structuring proposal into a workpiece.
 *
 * <p>The JSON input is a versioned object with an {@code elements} array.
 * Each entry contains the {@code page}, the
 * structure {@code type}, an optional {@code label} and optional
 * {@code metadata}. If several entries start on the same page, all
 * structures are created, but only the last entry of that page receives the
 * page and the following pages up to the next starting page.
 */
public class StructuringImportService {

    private static final String SCHEMA_ID =
        "https://kitodo.org/schemas/kitodo-production/structuring/1.0.0/schema.json";
    private static final ObjectMapper OBJECT_MAPPER = createObjectMapper();

    private static ObjectMapper createObjectMapper() {
        ObjectMapper mapper = new ObjectMapper()
            .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES);

        // Media identifiers and other text fields must be JSON strings.
        mapper.coercionConfigFor(LogicalType.Textual)
            .setCoercion(CoercionInputShape.Integer, CoercionAction.Fail)
            .setCoercion(CoercionInputShape.Float, CoercionAction.Fail)
            .setCoercion(CoercionInputShape.Boolean, CoercionAction.Fail);

        return mapper;
    }

    private record StructuringProposal(
        @JsonProperty("$schema") String schema,
        List<StructuringEntry> elements) {
    }

    /**
     * A structure entry in the structuring proposal.
     *
     * @param page canonical page identifier
     * @param type structure type from the ruleset
     * @param label optional label
     * @param metadata optional metadata entries
     */
    public record StructuringEntry(String page, String type, String label,
                                   List<StructuringMetadata> metadata) {
    }

    /**
     * A metadata entry of a structure entry.
     *
     * @param key metadata key
     * @param value metadata value
     */
    public record StructuringMetadata(String key, String value) {
    }

    /**
     * Reads a structuring proposal, validates it against the ruleset and
     * replaces the logical structure of the workpiece with it.
     * The workpiece is not saved.
     *
     * @param workpiece workpiece whose logical structure is replaced
     * @param process process used to resolve canonical media names
     * @param input JSON input stream
     * @param ruleset ruleset used to validate the structuring proposal
     * @param acquisitionStage current acquisition stage
     * @param priorityList preferred languages in order of priority
     * @return number of created structure elements
     * @throws IOException if the input cannot be read, is invalid or
     *         violates the ruleset constraints
     */
    public int importStructure(Workpiece workpiece, Process process, InputStream input,
                               RulesetManagementInterface ruleset, String acquisitionStage,
                               List<Locale.LanguageRange> priorityList) throws IOException {
        List<StructuringEntry> entries = readEntries(input);
        validateAgainstRuleset(workpiece, entries, ruleset, acquisitionStage, priorityList);
        List<LogicalDivision> divisions = createLogicalDivisions(workpiece, process, entries);
        replaceLogicalStructure(workpiece, divisions);
        return divisions.size();
    }

    private void validateAgainstRuleset(Workpiece workpiece,
                                        List<StructuringEntry> entries, RulesetManagementInterface ruleset,
                                        String acquisitionStage, List<Locale.LanguageRange> priorityList)
        throws IOException {

        String rootType = workpiece.getLogicalStructure().getType();
        // The proposal is flat, so all imported types must be allowed directly below the root.
        Map<String, String> allowedTypes = ruleset
            .getStructuralElementView(rootType, acquisitionStage, priorityList)
            .getAllowedSubstructuralElements();

        for (StructuringEntry entry : entries) {
            if (!allowedTypes.containsKey(entry.type())) {
                throw new StructuringImportException(Helper.getTranslation(
                    "dataEditor.structuringImport.typeNotAllowed", entry.type(), rootType, entry.page()));
            }

            validateMetadata(entry, ruleset.getStructuralElementView(
                entry.type(), acquisitionStage, priorityList));
        }
    }

    private void validateMetadata(StructuringEntry entry, StructuralElementViewInterface structureView)
        throws IOException {

        if (Objects.isNull(entry.metadata()) || entry.metadata().isEmpty()) {
            return;
        }

        Map<String, MetadataViewInterface> allowedMetadata = new HashMap<>();
        for (MetadataViewInterface definition : structureView.getAllowedMetadata()) {
            allowedMetadata.put(definition.getId(), definition);
        }

        // Check maximum cardinality, but allow mandatory metadata to be added later.
        Map<String, Integer> occurrences = new HashMap<>();
        for (StructuringMetadata metadata : entry.metadata()) {
            MetadataViewInterface definition = allowedMetadata.get(metadata.key());

            if (Objects.isNull(definition)) {
                throw new StructuringImportException(Helper.getTranslation(
                    "dataEditor.structuringImport.metadataNotAllowed", metadata.key(), entry.type(), entry.page()));
            }
            if (definition.isComplex()) {
                throw new StructuringImportException(Helper.getTranslation(
                    "dataEditor.structuringImport.complexMetadata", metadata.key(), entry.page()));
            }
            if (occurrences.merge(metadata.key(), 1, Integer::sum) > definition.getMaxOccurs()) {
                throw new StructuringImportException(Helper.getTranslation(
                    "dataEditor.structuringImport.tooManyOccurrences", metadata.key(), entry.page()));
            }
        }
    }

    private List<LogicalDivision> createLogicalDivisions(Workpiece workpiece, Process process,
                                                         List<StructuringEntry> entries) throws IOException {
        List<PhysicalDivision> pages = workpiece.getAllPhysicalDivisionChildrenFilteredByTypes(
            PhysicalDivision.TYPES);
        Map<String, Integer> pagePositions = findPagePositions(pages, process);
        // Group by physical position, preserving JSON order within each boundary.
        Map<Integer, List<StructuringEntry>> boundaries = new HashMap<>();
        for (StructuringEntry entry : entries) {
            Integer position = pagePositions.get(entry.page());
            if (Objects.isNull(position)) {
                throw new StructuringImportException(Helper.getTranslation("dataEditor.structuringImport.pageNotFound", entry.page()));
            }
            boundaries.computeIfAbsent(position, key -> new ArrayList<>()).add(entry);
        }

        List<LogicalDivision> divisions = new ArrayList<>();
        LogicalDivision activeDivision = null;
        for (int position = 0; position < pages.size(); position++) {
            PhysicalDivision page = pages.get(position);
            for (StructuringEntry entry : boundaries.getOrDefault(position, List.of())) {
                activeDivision = createDivision(entry, page);
                divisions.add(activeDivision);
            }
            // Only the last division starting here receives this page.
            // It remains active for subsequent pages until the next boundary.
            if (Objects.nonNull(activeDivision)) {
                activeDivision.getViews().add(View.of(page));
            }
        }
        return divisions;
    }

    /**
     * Reads a versioned JSON proposal and validates the required fields.
     * The published JSON Schema can be used by external producers.
     *
     * @param input JSON input stream
     * @return structuring entries
     * @throws IOException if the input cannot be parsed
     */
    public List<StructuringEntry> readEntries(InputStream input)
        throws IOException {

        JsonNode root = OBJECT_MAPPER.readTree(input);
        if (Objects.isNull(root) || root.isNull()) {
            throw new StructuringImportException(Helper.getTranslation("dataEditor.structuringImport.empty"));
        }
        if (!root.isObject()) {
            throw new StructuringImportException(Helper.getTranslation("dataEditor.structuringImport.invalidRoot"));
        }
        StructuringProposal proposal =
            OBJECT_MAPPER.treeToValue(root, StructuringProposal.class);
        if (!SCHEMA_ID.equals(proposal.schema())) {
            throw new StructuringImportException(Helper.getTranslation("dataEditor.structuringImport.unsupportedSchema"));
        }
        validateEntries(proposal.elements());
        return proposal.elements();
    }

    private void validateEntries(List<StructuringEntry> entries) throws IOException {
        if (Objects.isNull(entries) || entries.isEmpty()) {
            throw new StructuringImportException(Helper.getTranslation("dataEditor.structuringImport.empty"));
        }
        for (int index = 0; index < entries.size(); index++) {
            StructuringEntry entry = entries.get(index);
            String entryNumber = String.valueOf(index + 1);
            if (Objects.isNull(entry)) {
                throw new StructuringImportException(Helper.getTranslation("dataEditor.structuringImport.emptyEntry",
                    entryNumber));
            }
            if (StringUtils.isBlank(entry.page())) {
                throw new StructuringImportException(Helper.getTranslation("dataEditor.structuringImport.missingPage",
                    entryNumber));
            }
            if (StringUtils.isBlank(entry.type())) {
                throw new StructuringImportException(Helper.getTranslation("dataEditor.structuringImport.missingType",
                    entryNumber));
            }
            if (Objects.nonNull(entry.metadata())) {
                for (StructuringMetadata metadata : entry.metadata()) {
                    if (Objects.isNull(metadata) || StringUtils.isBlank(metadata.key())
                        || Objects.isNull(metadata.value())) {
                        throw new StructuringImportException(Helper.getTranslation(
                            "dataEditor.structuringImport.invalidMetadata", entryNumber));
                    }
                }
            }
        }
    }

    /**
     * Replaces the logical children of the workpiece root with the given
     * divisions and rebuilds the physical-to-logical assignments. Pages before
     * the first division remain directly assigned to the root.
     *
     * @param workpiece workpiece to modify
     * @param divisions new logical divisions
     */
    public void replaceLogicalStructure(Workpiece workpiece, List<LogicalDivision> divisions) {
        List<PhysicalDivision> pages = workpiece.getAllPhysicalDivisionChildrenFilteredByTypes(
            PhysicalDivision.TYPES);
        LogicalDivision root = workpiece.getLogicalStructure();

        pages.forEach(page -> page.getLogicalDivisions().clear());

        root.getChildren().clear();
        root.getViews().clear();
        root.getChildren().addAll(divisions);
        for (LogicalDivision division : divisions) {
            for (View view : division.getViews()) {
                view.getPhysicalDivision().getLogicalDivisions().add(division);
            }
        }
        for (PhysicalDivision page : pages) {
            if (page.getLogicalDivisions().isEmpty()) {
                root.getViews().add(View.of(page));
                page.getLogicalDivisions().add(root);
            }
        }
    }

    private Map<String, Integer> findPagePositions(List<PhysicalDivision> pages, Process process)
        throws IOException {
        Map<String, Integer> positions = new HashMap<>();
        for (int position = 0; position < pages.size(); position++) {
            String canonical = FolderService.getCanonical(process, pages.get(position));
            if (StringUtils.isBlank(canonical)) {
                continue;
            }
            Integer previous = positions.putIfAbsent(canonical, position);
            if (Objects.nonNull(previous) && previous != position) {
                throw new StructuringImportException(Helper.getTranslation(
                    "dataEditor.structuringImport.ambiguousFilename", canonical));
            }
        }
        return positions;
    }

    private LogicalDivision createDivision(StructuringEntry entry, PhysicalDivision startPage) {
        LogicalDivision division = new LogicalDivision();
        division.setType(entry.type());
        if (StringUtils.isNotBlank(entry.label())) {
            division.setLabel(entry.label());
        }
        // Position in Kitodo's combined structure tree, not the sibling index.
        // Divisions starting on the same physical page intentionally share this value.
        division.setOrder(startPage.getOrder());
        if (Objects.nonNull(entry.metadata())) {
            for (StructuringMetadata metadata : entry.metadata()) {
                MetadataEntry metadataEntry = new MetadataEntry();
                metadataEntry.setKey(metadata.key());
                metadataEntry.setValue(metadata.value());
                metadataEntry.setDomain(MdSec.DMD_SEC);
                division.getMetadata().add(metadataEntry);
            }
        }
        return division;
    }
}
