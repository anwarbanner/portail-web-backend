package portail.web.backend.exemple.portail.web.backend.service;

import org.apache.poi.ss.usermodel.*;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.multipart.MultipartFile;
import portail.web.backend.exemple.portail.web.backend.dto.LookupImportReport;
import portail.web.backend.exemple.portail.web.backend.dto.LookupImportReport.LookupImportRowError;
import portail.web.backend.exemple.portail.web.backend.dto.LookupImportReport.SheetSummary;
import portail.web.backend.exemple.portail.web.backend.entity.AbstractLookupEntity;
import portail.web.backend.exemple.portail.web.backend.exception.BadRequestException;
import portail.web.backend.exemple.portail.web.backend.exception.ResourceNotFoundException;
import portail.web.backend.exemple.portail.web.backend.service.support.LookupCatalog;

import java.io.IOException;
import java.text.Normalizer;
import java.util.*;

/**
 * Import Excel des compléments de norme (référentiels / lookups).
 *
 * <ul>
 *   <li>Avec un type : la feuille portant le nom du type (ou à défaut la première feuille) est importée dans ce type.</li>
 *   <li>Sans type : chaque feuille dont le nom correspond à un type (ex. "STATUT", "ICS_LEVEL2" ou "Statuts")
 *       est importée. Les feuilles sont traitées dans l'ordre de {@link LookupType}, donc les parents ICS
 *       (niveau 1, puis 2) sont créés avant leurs enfants, quel que soit l'ordre des onglets.</li>
 * </ul>
 *
 * Colonnes (en-tête insensible à la casse) : code*, name* (ou nom / libelle), description,
 * parentCode (ICS_LEVEL2 / ICS_LEVEL3 ; déduit du code complet, ex. "01.020", s'il est absent).
 */
@Service
public class LookupExcelImportService {

    public enum OnDuplicate { SKIP, UPDATE }

    private static final int MAX_CODE = 100;
    private static final int MAX_NAME = 180;
    private static final int MAX_DESCRIPTION = 2000;

    private static final Map<String, String> HEADER_ALIASES = Map.ofEntries(
            Map.entry("code", "code"),
            Map.entry("name", "name"),
            Map.entry("nom", "name"),
            Map.entry("libelle", "name"),
            Map.entry("label", "name"),
            Map.entry("description", "description"),
            Map.entry("parentcode", "parentcode"),
            Map.entry("codeparent", "parentcode"),
            Map.entry("parent", "parentcode")
    );

    /** Libellés français affichés dans l'interface, acceptés aussi comme noms d'onglet. */
    private static final Map<String, LookupType> SHEET_LABELS = Map.ofEntries(
            Map.entry("STATUTS", LookupType.STATUT),
            Map.entry("TYPES_DE_DOCUMENT", LookupType.DOCUMENT_TYPE),
            Map.entry("COLLECTIONS", LookupType.COLLECTION),
            Map.entry("BRANCHES_INDUSTRIELLES", LookupType.INDUSTRIAL_BRANCH),
            Map.entry("FAMILLES_DE_PRODUITS", LookupType.PRODUCT_FAMILY),
            Map.entry("SOUS_FAMILLES", LookupType.SUB_FAMILY),
            Map.entry("FILTRE_1", LookupType.FILTER1),
            Map.entry("ICS_NIVEAU_1", LookupType.ICS_LEVEL1),
            Map.entry("ICS_NIVEAU_2", LookupType.ICS_LEVEL2),
            Map.entry("ICS_NIVEAU_3", LookupType.ICS_LEVEL3)
    );

    private final LookupCatalog lookupCatalog;

    public LookupExcelImportService(LookupCatalog lookupCatalog) {
        this.lookupCatalog = lookupCatalog;
    }

    @Transactional
    public LookupImportReport importFromExcel(MultipartFile file, LookupType onlyType, OnDuplicate onDuplicate) {
        validateFile(file);

        try (Workbook workbook = new XSSFWorkbook(file.getInputStream())) {
            Map<LookupType, Sheet> sheets = selectSheets(workbook, onlyType);
            DataFormatter formatter = new DataFormatter();
            FormulaEvaluator evaluator = workbook.getCreationHelper().createFormulaEvaluator();

            List<SheetSummary> summaries = new ArrayList<>();
            List<LookupImportRowError> errors = new ArrayList<>();

            for (Map.Entry<LookupType, Sheet> entry : sheets.entrySet()) {
                summaries.add(importSheet(entry.getKey(), entry.getValue(), onDuplicate, formatter, evaluator, errors));
            }

            return new LookupImportReport(
                    summaries.stream().mapToInt(SheetSummary::totalRows).sum(),
                    summaries.stream().mapToInt(SheetSummary::created).sum(),
                    summaries.stream().mapToInt(SheetSummary::updated).sum(),
                    summaries.stream().mapToInt(SheetSummary::skipped).sum(),
                    errors.size(),
                    summaries,
                    errors
            );
        } catch (IOException ex) {
            throw new BadRequestException("Impossible de lire le fichier Excel: " + ex.getMessage());
        }
    }

    // ── Sélection des feuilles ───────────────────────────────────────────────

    private Map<LookupType, Sheet> selectSheets(Workbook workbook, LookupType onlyType) {
        if (workbook.getNumberOfSheets() == 0) {
            throw new BadRequestException("Le fichier Excel ne contient aucune feuille.");
        }

        Map<LookupType, Sheet> byType = new EnumMap<>(LookupType.class);
        for (Sheet sheet : workbook) {
            LookupType type = typeFromSheetName(sheet.getSheetName());
            if (type != null && !byType.containsKey(type)) {
                byType.put(type, sheet);
            }
        }

        if (onlyType != null) {
            Sheet sheet = byType.getOrDefault(onlyType, workbook.getSheetAt(0));
            return new EnumMap<>(Map.of(onlyType, sheet));
        }

        if (byType.isEmpty()) {
            throw new BadRequestException("Aucun onglet reconnu. Nommez chaque onglet avec un type : "
                    + Arrays.toString(LookupType.values()));
        }
        return byType; // EnumMap : ordre de LookupType, parents ICS avant enfants
    }

    static LookupType typeFromSheetName(String sheetName) {
        if (sheetName == null) return null;
        String key = Normalizer.normalize(sheetName.trim(), Normalizer.Form.NFD)
                .replaceAll("\\p{M}", "")
                .toUpperCase(Locale.ROOT)
                .replaceAll("[\\s\\-]+", "_");
        for (LookupType type : LookupType.values()) {
            if (type.name().equals(key)) return type;
        }
        return SHEET_LABELS.get(key);
    }

    // ── Import d'une feuille ─────────────────────────────────────────────────

    private SheetSummary importSheet(LookupType type, Sheet sheet, OnDuplicate onDuplicate,
                                     DataFormatter formatter, FormulaEvaluator evaluator,
                                     List<LookupImportRowError> errors) {
        Row headerRow = sheet.getRow(sheet.getFirstRowNum());
        if (headerRow == null) {
            return new SheetSummary(type.name(), sheet.getSheetName(), 0, 0, 0, 0, 0);
        }

        Map<String, Integer> col = buildColumnIndex(headerRow, formatter, evaluator);
        if (!col.containsKey("code") || !col.containsKey("name")) {
            errors.add(new LookupImportRowError(type.name(), headerRow.getRowNum() + 1, "",
                    "En-tête invalide : colonnes 'code' et 'name' obligatoires"));
            return new SheetSummary(type.name(), sheet.getSheetName(), 0, 0, 0, 0, 1);
        }

        int total = 0, created = 0, updated = 0, skipped = 0, sheetErrors = 0;

        for (int i = headerRow.getRowNum() + 1; i <= sheet.getLastRowNum(); i++) {
            Row row = sheet.getRow(i);
            String code = cell(row, col, "code", formatter, evaluator);
            String name = cell(row, col, "name", formatter, evaluator);
            String description = cell(row, col, "description", formatter, evaluator);
            String parentCode = cell(row, col, "parentcode", formatter, evaluator);

            if (code == null && name == null && description == null && parentCode == null) continue;
            total++;

            try {
                switch (importRow(type, code, name, description, parentCode, onDuplicate)) {
                    case CREATED -> created++;
                    case UPDATED -> updated++;
                    case SKIPPED -> skipped++;
                }
            } catch (BadRequestException | ResourceNotFoundException ex) {
                sheetErrors++;
                errors.add(new LookupImportRowError(type.name(), i + 1, code == null ? "" : code, ex.getMessage()));
            }
        }

        return new SheetSummary(type.name(), sheet.getSheetName(), total, created, updated, skipped, sheetErrors);
    }

    private enum RowOutcome { CREATED, UPDATED, SKIPPED }

    private RowOutcome importRow(LookupType type, String code, String name, String description,
                                 String parentCode, OnDuplicate onDuplicate) {
        if (code == null) throw new BadRequestException("Colonne 'code' obligatoire");
        if (name == null) throw new BadRequestException("Colonne 'name' obligatoire");
        checkLength("code", code, MAX_CODE);
        checkLength("name", name, MAX_NAME);
        if (description != null) checkLength("description", description, MAX_DESCRIPTION);

        Long parentId = resolveParentId(type, code, parentCode);
        String normalizedCode = lookupCatalog.normalizeCode(type, code, parentId);
        checkLength("code", normalizedCode, MAX_CODE);

        Optional<AbstractLookupEntity> existing = lookupCatalog.findByCode(type, normalizedCode);
        if (existing.isPresent() && onDuplicate == OnDuplicate.SKIP) {
            return RowOutcome.SKIPPED;
        }

        AbstractLookupEntity entity = existing.orElseGet(() -> lookupCatalog.newEntity(type));
        entity.setCode(normalizedCode);
        entity.setName(name);
        entity.setDescription(description);
        lookupCatalog.attachParent(entity, type, parentId);
        lookupCatalog.repository(type).save(entity);

        return existing.isPresent() ? RowOutcome.UPDATED : RowOutcome.CREATED;
    }

    private Long resolveParentId(LookupType type, String code, String parentCode) {
        LookupType parentType = lookupCatalog.parentType(type);
        if (parentType == null) return null;

        String effectiveParentCode = parentCode;
        if (effectiveParentCode == null && code.contains(".")) {
            effectiveParentCode = code.substring(0, code.lastIndexOf('.'));
        }
        if (effectiveParentCode == null) {
            throw new BadRequestException("Colonne 'parentCode' obligatoire pour " + type
                    + " (ou utilisez un code complet, ex. '01.020')");
        }

        String lookupCode = effectiveParentCode;
        return lookupCatalog.findByCode(parentType, lookupCode)
                .map(AbstractLookupEntity::getId)
                .orElseThrow(() -> new BadRequestException("Parent " + parentType + " introuvable : '" + lookupCode + "'"));
    }

    private void checkLength(String field, String value, int max) {
        if (value.length() > max) {
            throw new BadRequestException("'" + field + "' dépasse " + max + " caractères");
        }
    }

    // ── Lecture des cellules ─────────────────────────────────────────────────

    private Map<String, Integer> buildColumnIndex(Row headerRow, DataFormatter formatter, FormulaEvaluator evaluator) {
        Map<String, Integer> index = new HashMap<>();
        for (Cell cell : headerRow) {
            String raw = formatter.formatCellValue(cell, evaluator);
            if (raw == null || raw.isBlank()) continue;
            String key = Normalizer.normalize(raw, Normalizer.Form.NFD)
                    .replaceAll("\\p{M}", "")
                    .toLowerCase(Locale.ROOT)
                    .replaceAll("[\\s_\\-]+", "");
            String canonical = HEADER_ALIASES.get(key);
            if (canonical != null) {
                index.putIfAbsent(canonical, cell.getColumnIndex());
            }
        }
        return index;
    }

    /** Valeur texte de la cellule telle qu'affichée dans Excel, ou null si vide. */
    private String cell(Row row, Map<String, Integer> col, String key, DataFormatter formatter, FormulaEvaluator evaluator) {
        if (row == null) return null;
        Integer idx = col.get(key);
        if (idx == null) return null;
        Cell cell = row.getCell(idx);
        if (cell == null) return null;
        String value = formatter.formatCellValue(cell, evaluator).trim();
        return value.isEmpty() ? null : value;
    }

    private void validateFile(MultipartFile file) {
        if (file == null || file.isEmpty()) {
            throw new BadRequestException("Le fichier est vide.");
        }
        String name = file.getOriginalFilename();
        if (name == null || !name.toLowerCase(Locale.ROOT).endsWith(".xlsx")) {
            throw new BadRequestException("Seuls les fichiers .xlsx sont acceptés.");
        }
    }
}
