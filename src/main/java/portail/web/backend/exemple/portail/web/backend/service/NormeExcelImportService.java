package portail.web.backend.exemple.portail.web.backend.service;

import org.apache.poi.ss.usermodel.*;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.multipart.MultipartFile;
import portail.web.backend.exemple.portail.web.backend.dto.NormeImportReport;
import portail.web.backend.exemple.portail.web.backend.dto.NormeImportReport.CreatedLookup;
import portail.web.backend.exemple.portail.web.backend.dto.NormeImportReport.NormeImportRowError;
import portail.web.backend.exemple.portail.web.backend.entity.*;
import portail.web.backend.exemple.portail.web.backend.exception.BadRequestException;
import portail.web.backend.exemple.portail.web.backend.exception.ResourceNotFoundException;
import portail.web.backend.exemple.portail.web.backend.repository.NormeRepository;
import portail.web.backend.exemple.portail.web.backend.service.support.LookupCatalog;

import java.io.IOException;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.*;

@Service
public class NormeExcelImportService {

    private final NormeRepository normeRepository;
    private final LookupCatalog lookupCatalog;

    public NormeExcelImportService(NormeRepository normeRepository, LookupCatalog lookupCatalog) {
        this.normeRepository = normeRepository;
        this.lookupCatalog = lookupCatalog;
    }

    public enum OnDuplicate { SKIP, UPDATE }

    // Expected header names (case-insensitive, trimmed)
    private static final List<String> EXPECTED_HEADERS = List.of(
            "reference", "publicationdate", "titrefr", "titreen", "titrede",
            "descripteurfr", "descripteuren", "documentidentifier",
            "includedinsubscription", "afnorindex", "printnumber", "printdate",
            "mandatory", "regulationspecifique",
            "statutcode", "documenttypecode", "collectioncode",
            "industrialbranchcode", "productfamilycode", "subfamilycode",
            "filter1code", "icslevel1code", "icslevel2code", "icslevel3code",
            "pdffichier"
    );

    /** En-têtes acceptés pour le nom du PDF associé (normalisés : minuscules, sans espaces). */
    private static final List<String> PDF_FILE_HEADERS = List.of("pdffichier", "fichierpdf", "pdffile", "pdf");

    public NormeImportReport importFromExcel(MultipartFile file, OnDuplicate onDuplicate) {
        return importFromExcel(file, onDuplicate, false);
    }

    /**
     * @param autoCreateLookups si vrai, un code de complément de norme absent de la base (statutCode,
     *                          collectionCode, icsLevel2Code…) est créé au lieu de rejeter la ligne.
     *                          Le nom vient de la colonne optionnelle "&lt;type&gt;Nom" (ex. statutNom), sinon du code.
     */
    @Transactional
    public NormeImportReport importFromExcel(MultipartFile file, OnDuplicate onDuplicate, boolean autoCreateLookups) {
        validateFile(file);
        ImportContext ctx = new ImportContext(autoCreateLookups);

        try (Workbook workbook = new XSSFWorkbook(file.getInputStream())) {
            Sheet sheet = workbook.getSheetAt(0);
            Row headerRow = sheet.getRow(0);
            if (headerRow == null) {
                throw new BadRequestException("Le fichier Excel est vide ou ne contient pas de ligne d'en-tête.");
            }

            Map<String, Integer> colIndex = buildColumnIndex(headerRow);
            validateRequiredHeaders(colIndex);

            int created = 0, updated = 0, skipped = 0;
            List<NormeImportRowError> errors = new ArrayList<>();

            int lastRow = sheet.getLastRowNum();
            for (int i = 1; i <= lastRow; i++) {
                Row row = sheet.getRow(i);
                if (row == null || isRowEmpty(row)) continue;

                String reference = getString(row, colIndex, "reference");
                if (reference == null || reference.isBlank()) {
                    errors.add(new NormeImportRowError(i + 1, "", "Colonne 'reference' obligatoire manquante"));
                    continue;
                }

                try {
                    Optional<Norme> existing = normeRepository.findByReference(reference);
                    if (existing.isPresent()) {
                        if (onDuplicate == OnDuplicate.SKIP) {
                            skipped++;
                        } else {
                            applyRow(existing.get(), row, colIndex, ctx);
                            normeRepository.save(existing.get());
                            updated++;
                        }
                    } else {
                        Norme norme = new Norme();
                        norme.setReference(reference);
                        applyRow(norme, row, colIndex, ctx);
                        normeRepository.save(norme);
                        created++;
                    }
                } catch (Exception ex) {
                    errors.add(new NormeImportRowError(i + 1, reference, ex.getMessage()));
                }
            }

            int totalRows = lastRow;
            return new NormeImportReport(totalRows, created, updated, skipped, errors.size(), errors, ctx.created);

        } catch (BadRequestException ex) {
            throw ex;
        } catch (IOException ex) {
            throw new BadRequestException("Impossible de lire le fichier Excel: " + ex.getMessage());
        }
    }

    private void applyRow(Norme norme, Row row, Map<String, Integer> col, ImportContext ctx) {
        norme.setPublicationDate(getDate(row, col, "publicationdate"));
        norme.setTitreFr(getString(row, col, "titrefr"));
        norme.setTitreEn(getString(row, col, "titreen"));
        norme.setTitreDe(getString(row, col, "titrede"));
        norme.setDescripteurFr(getString(row, col, "descripteurfr"));
        norme.setDescripteurEn(getString(row, col, "descripteuren"));
        norme.setDocumentIdentifier(getString(row, col, "documentidentifier"));
        norme.setAfnorIndex(getString(row, col, "afnorindex"));
        norme.setPrintNumber(getString(row, col, "printnumber"));
        norme.setPrintDate(getDate(row, col, "printdate"));
        norme.setRegulationSpecifique(getString(row, col, "regulationspecifique"));

        // Colonne optionnelle : on ne touche à la valeur que si la colonne existe dans le fichier,
        // pour qu'un ancien modèle sans cette colonne n'efface pas les noms déjà importés.
        PDF_FILE_HEADERS.stream().filter(col::containsKey).findFirst()
                .ifPresent(key -> norme.setPdfSourceName(normalizePdfFileName(getString(row, col, key))));

        Boolean includedInSub = getBoolean(row, col, "includedinsubscription");
        norme.setIncludedInSubscription(includedInSub != null && includedInSub);

        Boolean mandatory = getBoolean(row, col, "mandatory");
        norme.setMandatory(mandatory != null && mandatory);

        norme.setStatut((Statut) lookup(LookupType.STATUT, row, col, "statut", null, ctx));
        norme.setDocumentType((DocumentType) lookup(LookupType.DOCUMENT_TYPE, row, col, "documenttype", null, ctx));
        norme.setCollection((NormeCollection) lookup(LookupType.COLLECTION, row, col, "collection", null, ctx));
        norme.setIndustrialBranch((IndustrialBranch) lookup(LookupType.INDUSTRIAL_BRANCH, row, col, "industrialbranch", null, ctx));
        norme.setProductFamily((ProductFamily) lookup(LookupType.PRODUCT_FAMILY, row, col, "productfamily", null, ctx));
        norme.setSubFamily((SubFamily) lookup(LookupType.SUB_FAMILY, row, col, "subfamily", null, ctx));
        norme.setFilter1((Filter1) lookup(LookupType.FILTER1, row, col, "filter1", null, ctx));

        // ICS : le niveau parent de la même ligne sert de parent au niveau suivant
        IcsLevel1 ics1 = (IcsLevel1) lookup(LookupType.ICS_LEVEL1, row, col, "icslevel1", null, ctx);
        IcsLevel2 ics2 = (IcsLevel2) lookup(LookupType.ICS_LEVEL2, row, col, "icslevel2", ics1, ctx);
        IcsLevel3 ics3 = (IcsLevel3) lookup(LookupType.ICS_LEVEL3, row, col, "icslevel3", ics2, ctx);
        norme.setIcsLevel1(ics1);
        norme.setIcsLevel2(ics2);
        norme.setIcsLevel3(ics3);
    }

    /**
     * Ne garde que le nom du fichier (sans dossier) et ajoute ".pdf" s'il manque.
     * Ex. "C:\\docs\\ISO-9001.pdf" → "ISO-9001.pdf", "NF-EN-1090" → "NF-EN-1090.pdf".
     */
    static String normalizePdfFileName(String value) {
        if (value == null || value.isBlank()) return null;
        String name = value.trim().replace('\\', '/');
        name = name.substring(name.lastIndexOf('/') + 1).trim();
        if (name.isEmpty()) return null;
        if (!name.toLowerCase().endsWith(".pdf")) name = name + ".pdf";
        if (name.length() > 255) {
            throw new BadRequestException("pdfFichier dépasse 255 caractères : '" + value + "'");
        }
        return name;
    }

    // ── Compléments de norme ─────────────────────────────────────────────────

    private static final class ImportContext {
        final boolean autoCreate;
        final List<CreatedLookup> created = new ArrayList<>();

        ImportContext(boolean autoCreate) {
            this.autoCreate = autoCreate;
        }
    }

    /** Lit "&lt;prefix&gt;Code" (et "&lt;prefix&gt;Nom" / "&lt;prefix&gt;Name") puis résout ou crée le complément. */
    private AbstractLookupEntity lookup(LookupType type, Row row, Map<String, Integer> col, String prefix,
                                        AbstractLookupEntity parent, ImportContext ctx) {
        String code = getString(row, col, prefix + "code");
        String name = Optional.ofNullable(getString(row, col, prefix + "nom")).orElse(getString(row, col, prefix + "name"));
        return resolveLookup(type, code, name, parent, ctx);
    }

    private AbstractLookupEntity resolveLookup(LookupType type, String rawCode, String name,
                                               AbstractLookupEntity parent, ImportContext ctx) {
        if (rawCode == null || rawCode.isBlank()) return null;
        String code = rawCode.trim();

        Optional<AbstractLookupEntity> found = lookupCatalog.findByCode(type, code);
        if (found.isPresent()) return found.get();

        LookupType parentType = lookupCatalog.parentType(type);
        // ICS saisi en suffixe ("020") avec le parent de la ligne : on cherche le code complet ("01.020")
        if (parentType != null && parent != null) {
            String fullCode = lookupCatalog.normalizeCode(type, code, parent.getId());
            found = lookupCatalog.findByCode(type, fullCode);
            if (found.isPresent()) return found.get();
        }

        if (!ctx.autoCreate) {
            throw new BadRequestException("Code introuvable: '" + code + "'");
        }

        // Création : pour un ICS sans parent sur la ligne, le parent est déduit du code complet ("01.020" → "01")
        if (parentType != null && parent == null) {
            if (!code.contains(".")) {
                throw new BadRequestException("Impossible de créer " + type + " '" + code
                        + "' : indiquez le niveau ICS parent sur la ligne ou un code complet (ex. '01.020')");
            }
            parent = resolveLookup(parentType, code.substring(0, code.lastIndexOf('.')), null, null, ctx);
        }

        Long parentId = parent == null ? null : parent.getId();
        String normalizedCode = lookupCatalog.normalizeCode(type, code, parentId);
        String finalName = (name == null || name.isBlank()) ? normalizedCode : name.trim();
        if (normalizedCode.length() > 100 || finalName.length() > 180) {
            throw new BadRequestException("Code ou nom trop long pour créer " + type + " '" + normalizedCode + "'");
        }

        AbstractLookupEntity entity = lookupCatalog.newEntity(type);
        entity.setCode(normalizedCode);
        entity.setName(finalName);
        try {
            lookupCatalog.attachParent(entity, type, parentId);
        } catch (ResourceNotFoundException ex) {
            throw new BadRequestException(ex.getMessage());
        }
        AbstractLookupEntity saved = lookupCatalog.repository(type).save(entity);
        ctx.created.add(new CreatedLookup(type.name(), saved.getCode(), saved.getName()));
        return saved;
    }

    private Map<String, Integer> buildColumnIndex(Row headerRow) {
        Map<String, Integer> index = new HashMap<>();
        for (Cell cell : headerRow) {
            String name = getCellStringValue(cell);
            if (name != null) {
                index.put(name.trim().toLowerCase().replaceAll("\\s+", ""), cell.getColumnIndex());
            }
        }
        return index;
    }

    private void validateRequiredHeaders(Map<String, Integer> colIndex) {
        if (!colIndex.containsKey("reference")) {
            throw new BadRequestException("Colonne obligatoire manquante dans l'en-tête: 'reference'");
        }
    }

    private void validateFile(MultipartFile file) {
        if (file == null || file.isEmpty()) {
            throw new BadRequestException("Le fichier est vide.");
        }
        String name = file.getOriginalFilename();
        if (name == null || !name.toLowerCase().endsWith(".xlsx")) {
            throw new BadRequestException("Seuls les fichiers .xlsx sont acceptés.");
        }
    }

    private String getString(Row row, Map<String, Integer> col, String key) {
        Integer idx = col.get(key);
        if (idx == null) return null;
        Cell cell = row.getCell(idx);
        return getCellStringValue(cell);
    }

    private LocalDate getDate(Row row, Map<String, Integer> col, String key) {
        Integer idx = col.get(key);
        if (idx == null) return null;
        Cell cell = row.getCell(idx);
        if (cell == null) return null;
        if (cell.getCellType() == CellType.NUMERIC && DateUtil.isCellDateFormatted(cell)) {
            return cell.getLocalDateTimeCellValue().toLocalDate();
        }
        String val = getCellStringValue(cell);
        if (val == null || val.isBlank()) return null;
        try {
            return LocalDate.parse(val.trim());
        } catch (DateTimeParseException ex) {
            throw new BadRequestException("Format de date invalide pour '" + key + "': '" + val + "' (attendu: yyyy-MM-dd)");
        }
    }

    private Boolean getBoolean(Row row, Map<String, Integer> col, String key) {
        Integer idx = col.get(key);
        if (idx == null) return null;
        Cell cell = row.getCell(idx);
        if (cell == null) return null;
        if (cell.getCellType() == CellType.BOOLEAN) return cell.getBooleanCellValue();
        String val = getCellStringValue(cell);
        if (val == null || val.isBlank()) return null;
        return "true".equalsIgnoreCase(val.trim()) || "oui".equalsIgnoreCase(val.trim()) || "1".equals(val.trim());
    }

    private String getCellStringValue(Cell cell) {
        if (cell == null) return null;
        return switch (cell.getCellType()) {
            case STRING -> cell.getStringCellValue().trim();
            case NUMERIC -> {
                double d = cell.getNumericCellValue();
                yield (d == Math.floor(d)) ? String.valueOf((long) d) : String.valueOf(d);
            }
            case BOOLEAN -> String.valueOf(cell.getBooleanCellValue());
            case FORMULA -> cell.getCellFormula();
            default -> null;
        };
    }

    private boolean isRowEmpty(Row row) {
        for (Cell cell : row) {
            if (cell != null && cell.getCellType() != CellType.BLANK) {
                String val = getCellStringValue(cell);
                if (val != null && !val.isBlank()) return false;
            }
        }
        return true;
    }
}
