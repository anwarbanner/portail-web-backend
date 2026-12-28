package portail.web.backend.exemple.portail.web.backend.junit_test;

import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.ss.usermodel.Workbook;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.BeforeEach;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.test.util.ReflectionTestUtils;
import portail.web.backend.exemple.portail.web.backend.service.support.LookupCatalog;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.mock.web.MockMultipartFile;
import portail.web.backend.exemple.portail.web.backend.dto.NormeImportReport;
import portail.web.backend.exemple.portail.web.backend.entity.*;
import portail.web.backend.exemple.portail.web.backend.exception.BadRequestException;
import portail.web.backend.exemple.portail.web.backend.repository.*;
import portail.web.backend.exemple.portail.web.backend.service.NormeExcelImportService;
import portail.web.backend.exemple.portail.web.backend.service.NormeExcelImportService.OnDuplicate;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * Tests unitaires du NormeExcelImportService.
 * Vérifie la validation du fichier, le parsing des colonnes,
 * la gestion des doublons (SKIP/UPDATE) et l'accumulation des erreurs par ligne.
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class NormeExcelImportServiceTest {

    @Mock NormeRepository normeRepository;
    @Mock StatutRepository statutRepository;
    @Mock DocumentTypeRepository documentTypeRepository;
    @Mock NormeCollectionRepository normeCollectionRepository;
    @Mock IndustrialBranchRepository industrialBranchRepository;
    @Mock ProductFamilyRepository productFamilyRepository;
    @Mock SubFamilyRepository subFamilyRepository;
    @Mock Filter1Repository filter1Repository;
    @Mock IcsLevel1Repository icsLevel1Repository;
    @Mock IcsLevel2Repository icsLevel2Repository;
    @Mock IcsLevel3Repository icsLevel3Repository;

    NormeExcelImportService service;

    @BeforeEach
    void setUp() {
        LookupCatalog catalog = new LookupCatalog(statutRepository, documentTypeRepository, normeCollectionRepository,
                industrialBranchRepository, productFamilyRepository, subFamilyRepository, filter1Repository,
                icsLevel1Repository, icsLevel2Repository, icsLevel3Repository);
        service = new NormeExcelImportService(normeRepository, catalog);
    }

    // ── Builders XLSX en mémoire ──────────────────────────────────────────────

    /** Crée un fichier .xlsx en mémoire avec header + lignes de données. */
    private MockMultipartFile xlsx(String[] headers, String[]... rows) throws IOException {
        try (Workbook wb = new XSSFWorkbook()) {
            Sheet sheet = wb.createSheet();
            Row headerRow = sheet.createRow(0);
            for (int c = 0; c < headers.length; c++) {
                headerRow.createCell(c).setCellValue(headers[c]);
            }
            for (int r = 0; r < rows.length; r++) {
                Row dataRow = sheet.createRow(r + 1);
                for (int c = 0; c < rows[r].length; c++) {
                    if (rows[r][c] != null) {
                        dataRow.createCell(c).setCellValue(rows[r][c]);
                    }
                }
            }
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            wb.write(out);
            return new MockMultipartFile(
                    "file", "normes.xlsx",
                    "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
                    out.toByteArray());
        }
    }

    private static final String[] MINIMAL_HEADERS = {"reference"};
    private static final String[] FULL_HEADERS = {
            "reference", "publicationDate", "titreFr", "titreEn", "titreDe",
            "descripteurFr", "descripteurEn", "documentIdentifier",
            "includedInSubscription", "afnorIndex", "printNumber", "printDate",
            "mandatory", "regulationSpecifique",
            "statutCode", "documentTypeCode", "collectionCode",
            "industrialBranchCode", "productFamilyCode", "subFamilyCode",
            "filter1Code", "icsLevel1Code", "icsLevel2Code", "icsLevel3Code"
    };

    // ── Validation du fichier ─────────────────────────────────────────────────

    @Test
    void fichierNull_throwsBadRequest() {
        assertThrows(BadRequestException.class,
                () -> service.importFromExcel(null, OnDuplicate.SKIP));
    }

    @Test
    void fichierVide_throwsBadRequest() {
        MockMultipartFile empty = new MockMultipartFile(
                "file", "normes.xlsx", "application/xlsx", new byte[0]);
        assertThrows(BadRequestException.class,
                () -> service.importFromExcel(empty, OnDuplicate.SKIP));
    }

    @Test
    void fichierCsv_throwsBadRequest() {
        MockMultipartFile csv = new MockMultipartFile(
                "file", "normes.csv", "text/csv", "reference\nISO-001".getBytes());
        assertThrows(BadRequestException.class,
                () -> service.importFromExcel(csv, OnDuplicate.SKIP));
    }

    @Test
    void sansCOlonneReference_throwsBadRequest() throws IOException {
        // Header sans colonne "reference"
        MockMultipartFile file = xlsx(new String[]{"titreFr", "titreDe"}, new String[]{"Titre", "DE"});
        assertThrows(BadRequestException.class,
                () -> service.importFromExcel(file, OnDuplicate.SKIP));
    }

    // ── Création ──────────────────────────────────────────────────────────────

    @Test
    void ligneValide_normeInexistante_created() throws IOException {
        MockMultipartFile file = xlsx(MINIMAL_HEADERS, new String[]{"ISO-001"});
        when(normeRepository.findByReference("ISO-001")).thenReturn(Optional.empty());
        when(normeRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));

        NormeImportReport report = service.importFromExcel(file, OnDuplicate.SKIP);

        assertEquals(1, report.created());
        assertEquals(0, report.errors());
        assertEquals(0, report.skipped());
        verify(normeRepository).save(any());
    }

    @Test
    void referenceVideDansLigne_rowError() throws IOException {
        // La ligne doit avoir au moins un champ non-vide pour ne pas être détectée comme vide
        // On met titreFr renseigné mais reference="" → le service doit signaler l'erreur
        MockMultipartFile file = xlsx(
                new String[]{"reference", "titreFr"},
                new String[]{"", "Norme sans référence"});

        NormeImportReport report = service.importFromExcel(file, OnDuplicate.SKIP);

        assertEquals(0, report.created());
        assertEquals(1, report.errors());
        assertFalse(report.rowErrors().isEmpty());
        verify(normeRepository, never()).save(any());
    }

    // ── Gestion des doublons ─────────────────────────────────────────────────

    @Test
    void referenceDupliquee_skip_skipped() throws IOException {
        MockMultipartFile file = xlsx(MINIMAL_HEADERS, new String[]{"ISO-001"});
        Norme existing = new Norme();
        existing.setReference("ISO-001");
        when(normeRepository.findByReference("ISO-001")).thenReturn(Optional.of(existing));

        NormeImportReport report = service.importFromExcel(file, OnDuplicate.SKIP);

        assertEquals(0, report.created());
        assertEquals(1, report.skipped());
        assertEquals(0, report.errors());
        verify(normeRepository, never()).save(any());
    }

    @Test
    void referenceDupliquee_update_updated() throws IOException {
        MockMultipartFile file = xlsx(MINIMAL_HEADERS, new String[]{"ISO-001"});
        Norme existing = new Norme();
        existing.setReference("ISO-001");
        when(normeRepository.findByReference("ISO-001")).thenReturn(Optional.of(existing));
        when(normeRepository.save(existing)).thenReturn(existing);

        NormeImportReport report = service.importFromExcel(file, OnDuplicate.UPDATE);

        assertEquals(0, report.created());
        assertEquals(1, report.updated());
        assertEquals(0, report.errors());
        verify(normeRepository).save(existing);
    }

    // ── Erreurs de données ────────────────────────────────────────────────────

    @Test
    void codeStatutInvalide_rowError() throws IOException {
        MockMultipartFile file = xlsx(FULL_HEADERS,
                new String[]{"ISO-001", null, "Titre", null, null, null, null, null,
                        null, null, null, null, null, null,
                        "CODE_INEXISTANT", null, null, null, null, null, null, null, null, null});

        when(normeRepository.findByReference("ISO-001")).thenReturn(Optional.empty());
        when(statutRepository.findByCode("CODE_INEXISTANT")).thenReturn(Optional.empty());

        NormeImportReport report = service.importFromExcel(file, OnDuplicate.SKIP);

        assertEquals(0, report.created());
        assertEquals(1, report.errors());
        assertTrue(report.rowErrors().get(0).message().contains("CODE_INEXISTANT"));
    }

    @Test
    void dateFormatInvalide_rowError() throws IOException {
        // publicationDate avec format incorrect
        MockMultipartFile file = xlsx(FULL_HEADERS,
                new String[]{"ISO-002", "32/13/2026", "Titre", null, null, null, null, null,
                        null, null, null, null, null, null,
                        null, null, null, null, null, null, null, null, null, null});

        when(normeRepository.findByReference("ISO-002")).thenReturn(Optional.empty());

        NormeImportReport report = service.importFromExcel(file, OnDuplicate.SKIP);

        assertEquals(1, report.errors());
    }

    // ── Parsing booléens ─────────────────────────────────────────────────────

    @Test
    void booleanOui_interpretaCommeTrue() throws IOException {
        // includedInSubscription = "oui" → true
        MockMultipartFile file = xlsx(
                new String[]{"reference", "includedInSubscription"},
                new String[]{"ISO-003", "oui"});

        when(normeRepository.findByReference("ISO-003")).thenReturn(Optional.empty());
        when(normeRepository.save(any())).thenAnswer(inv -> {
            Norme n = inv.getArgument(0);
            assertTrue(n.isIncludedInSubscription());
            return n;
        });

        NormeImportReport report = service.importFromExcel(file, OnDuplicate.SKIP);
        assertEquals(1, report.created());
    }

    // ── Rapport global ────────────────────────────────────────────────────────

    @Test
    void rapportTotalRows_correspondAuNombreDeLignesDonnees() throws IOException {
        MockMultipartFile file = xlsx(MINIMAL_HEADERS,
                new String[]{"ISO-A"},
                new String[]{"ISO-B"},
                new String[]{"ISO-C"});

        when(normeRepository.findByReference(anyString())).thenReturn(Optional.empty());
        when(normeRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));

        NormeImportReport report = service.importFromExcel(file, OnDuplicate.SKIP);

        assertEquals(3, report.created());
        assertEquals(0, report.errors());
    }

    // ── Colonne pdfFichier ────────────────────────────────────────────────────

    @Test
    void pdfFichier_estEnregistre_sansDossier_etAvecExtension() throws IOException {
        MockMultipartFile file = xlsx(new String[]{"reference", "pdfFichier"},
                new String[]{"ISO-P1", "C:\\docs\\normes\\ISO-P1.pdf"},
                new String[]{"ISO-P2", "ISO-P2"});

        java.util.Map<String, String> saved = new java.util.HashMap<>();
        when(normeRepository.findByReference(anyString())).thenReturn(Optional.empty());
        when(normeRepository.save(any())).thenAnswer(inv -> {
            Norme n = inv.getArgument(0);
            saved.put(n.getReference(), n.getPdfSourceName());
            return n;
        });

        NormeImportReport report = service.importFromExcel(file, OnDuplicate.SKIP);

        assertEquals(2, report.created());
        assertEquals("ISO-P1.pdf", saved.get("ISO-P1"));
        assertEquals("ISO-P2.pdf", saved.get("ISO-P2"));
    }

    @Test
    void sansColonnePdfFichier_update_neEffacePasLaValeurExistante() throws IOException {
        Norme existing = new Norme();
        existing.setReference("ISO-P3");
        existing.setPdfSourceName("ancien.pdf");
        when(normeRepository.findByReference("ISO-P3")).thenReturn(Optional.of(existing));
        when(normeRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));

        service.importFromExcel(xlsx(new String[]{"reference", "titreFr"}, new String[]{"ISO-P3", "Titre"}), OnDuplicate.UPDATE);

        assertEquals("ancien.pdf", existing.getPdfSourceName());
    }

    // ── Création automatique des compléments de norme ────────────────────────

    private static final String[] LOOKUP_HEADERS = {"reference", "statutCode", "statutNom",
            "icsLevel1Code", "icsLevel2Code", "icsLevel3Code"};

    /** Repositories ICS + statut branchés sur des maps en mémoire, avec ids générés. */
    private final Map<String, Statut> statuts = new java.util.HashMap<>();
    private final Map<String, IcsLevel1> ics1 = new java.util.HashMap<>();
    private final Map<String, IcsLevel2> ics2 = new java.util.HashMap<>();
    private final Map<String, IcsLevel3> ics3 = new java.util.HashMap<>();

    private void inMemoryLookups() {
        java.util.concurrent.atomic.AtomicLong ids = new java.util.concurrent.atomic.AtomicLong(100);
        when(statutRepository.findByCode(anyString())).thenAnswer(inv -> Optional.ofNullable(statuts.get(inv.<String>getArgument(0))));
        when(statutRepository.save(any())).thenAnswer(inv -> { Statut e = inv.getArgument(0); ReflectionTestUtils.setField(e, "id", ids.incrementAndGet()); statuts.put(e.getCode(), e); return e; });

        when(icsLevel1Repository.findByCode(anyString())).thenAnswer(inv -> Optional.ofNullable(ics1.get(inv.<String>getArgument(0))));
        when(icsLevel1Repository.findById(anyLong())).thenAnswer(inv -> ics1.values().stream().filter(e -> e.getId().equals(inv.getArgument(0))).findFirst());
        when(icsLevel1Repository.save(any())).thenAnswer(inv -> { IcsLevel1 e = inv.getArgument(0); ReflectionTestUtils.setField(e, "id", ids.incrementAndGet()); ics1.put(e.getCode(), e); return e; });

        when(icsLevel2Repository.findByCode(anyString())).thenAnswer(inv -> Optional.ofNullable(ics2.get(inv.<String>getArgument(0))));
        when(icsLevel2Repository.findById(anyLong())).thenAnswer(inv -> ics2.values().stream().filter(e -> e.getId().equals(inv.getArgument(0))).findFirst());
        when(icsLevel2Repository.save(any())).thenAnswer(inv -> { IcsLevel2 e = inv.getArgument(0); ReflectionTestUtils.setField(e, "id", ids.incrementAndGet()); ics2.put(e.getCode(), e); return e; });

        when(icsLevel3Repository.findByCode(anyString())).thenAnswer(inv -> Optional.ofNullable(ics3.get(inv.<String>getArgument(0))));
        when(icsLevel3Repository.save(any())).thenAnswer(inv -> { IcsLevel3 e = inv.getArgument(0); ReflectionTestUtils.setField(e, "id", ids.incrementAndGet()); ics3.put(e.getCode(), e); return e; });

        when(normeRepository.findByReference(anyString())).thenReturn(Optional.empty());
    }

    private final Map<String, Norme> savedNormes = new java.util.HashMap<>();

    private void captureNormes() {
        when(normeRepository.save(any())).thenAnswer(inv -> { Norme n = inv.getArgument(0); savedNormes.put(n.getReference(), n); return n; });
    }

    @Test
    void autoCreate_statutInconnu_estCreeAvecSonNom_etLieALaNorme() throws IOException {
        inMemoryLookups();
        captureNormes();

        NormeImportReport report = service.importFromExcel(xlsx(LOOKUP_HEADERS,
                new String[]{"ISO-A1", "EN_VIGUEUR", "En vigueur", null, null, null}), OnDuplicate.SKIP, true);

        assertEquals(1, report.created());
        assertEquals(0, report.errors());
        assertEquals(1, report.createdLookups().size());
        assertEquals("STATUT", report.createdLookups().get(0).type());
        assertEquals("En vigueur", statuts.get("EN_VIGUEUR").getName());
        assertSame(statuts.get("EN_VIGUEUR"), savedNormes.get("ISO-A1").getStatut());
    }

    @Test
    void autoCreate_sansColonneNom_utiliseLeCodeCommeNom() throws IOException {
        inMemoryLookups();
        captureNormes();

        service.importFromExcel(xlsx(new String[]{"reference", "statutCode"}, new String[]{"ISO-A2", "ANNULEE"}),
                OnDuplicate.SKIP, true);

        assertEquals("ANNULEE", statuts.get("ANNULEE").getName());
    }

    @Test
    void autoCreate_memeCodeSurPlusieursLignes_creeUneSeuleFois() throws IOException {
        inMemoryLookups();
        captureNormes();

        NormeImportReport report = service.importFromExcel(xlsx(LOOKUP_HEADERS,
                new String[]{"ISO-B1", "NOUVEAU", null, null, null, null},
                new String[]{"ISO-B2", "NOUVEAU", null, null, null, null}), OnDuplicate.SKIP, true);

        assertEquals(2, report.created());
        assertEquals(1, report.createdLookups().size());
        verify(statutRepository, times(1)).save(any());
        assertSame(savedNormes.get("ISO-B1").getStatut(), savedNormes.get("ISO-B2").getStatut());
    }

    @Test
    void autoCreate_complementExistant_estReutilise() throws IOException {
        inMemoryLookups();
        captureNormes();
        Statut existant = new Statut();
        existant.setCode("EXISTANT");
        existant.setName("Déjà là");
        statuts.put("EXISTANT", existant);

        NormeImportReport report = service.importFromExcel(xlsx(LOOKUP_HEADERS,
                new String[]{"ISO-C1", "EXISTANT", "Autre nom", null, null, null}), OnDuplicate.SKIP, true);

        assertTrue(report.createdLookups().isEmpty());
        assertEquals("Déjà là", existant.getName());
        verify(statutRepository, never()).save(any());
    }

    @Test
    void autoCreate_hierarchieIcs_suffixes_creeLesTroisNiveauxLies() throws IOException {
        inMemoryLookups();
        captureNormes();

        NormeImportReport report = service.importFromExcel(xlsx(LOOKUP_HEADERS,
                new String[]{"ISO-D1", null, null, "99", "010", "20"}), OnDuplicate.SKIP, true);

        assertEquals(0, report.errors(), () -> report.rowErrors().toString());
        assertEquals(List.of("ICS_LEVEL1", "ICS_LEVEL2", "ICS_LEVEL3"),
                report.createdLookups().stream().map(NormeImportReport.CreatedLookup::type).toList());
        assertTrue(ics2.containsKey("99.010"));
        assertTrue(ics3.containsKey("99.010.020"));
        assertSame(ics1.get("99"), ics2.get("99.010").getIcsLevel1());
        assertSame(ics2.get("99.010"), ics3.get("99.010.020").getIcsLevel2());
        Norme n = savedNormes.get("ISO-D1");
        assertSame(ics3.get("99.010.020"), n.getIcsLevel3());
    }

    @Test
    void autoCreate_icsNiveau2CodeComplet_sansNiveau1_creeAussiLeParent() throws IOException {
        inMemoryLookups();
        captureNormes();

        NormeImportReport report = service.importFromExcel(xlsx(LOOKUP_HEADERS,
                new String[]{"ISO-E1", null, null, null, "88.020", null}), OnDuplicate.SKIP, true);

        assertEquals(0, report.errors(), () -> report.rowErrors().toString());
        assertTrue(ics1.containsKey("88"));
        assertSame(ics1.get("88"), ics2.get("88.020").getIcsLevel1());
    }

    @Test
    void autoCreate_icsNiveau2Suffixe_sansParent_estUneErreur() throws IOException {
        inMemoryLookups();
        captureNormes();

        NormeImportReport report = service.importFromExcel(xlsx(LOOKUP_HEADERS,
                new String[]{"ISO-F1", null, null, null, "020", null}), OnDuplicate.SKIP, true);

        assertEquals(1, report.errors());
        assertTrue(report.rowErrors().get(0).message().contains("ICS parent"));
        assertTrue(ics2.isEmpty());
    }

    @Test
    void sansAutoCreate_codeIcsSuffixe_avecParentExistant_estResolu() throws IOException {
        inMemoryLookups();
        captureNormes();
        service.importFromExcel(xlsx(LOOKUP_HEADERS, new String[]{"ISO-G0", null, null, "77", "030", null}), OnDuplicate.SKIP, true);

        NormeImportReport report = service.importFromExcel(xlsx(LOOKUP_HEADERS,
                new String[]{"ISO-G1", null, null, "77", "030", null}), OnDuplicate.SKIP, false);

        assertEquals(0, report.errors(), () -> report.rowErrors().toString());
        assertSame(ics2.get("77.030"), savedNormes.get("ISO-G1").getIcsLevel2());
    }
}
