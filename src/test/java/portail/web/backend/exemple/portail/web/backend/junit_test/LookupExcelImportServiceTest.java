package portail.web.backend.exemple.portail.web.backend.junit_test;

import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.ss.usermodel.Workbook;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.util.ReflectionTestUtils;
import portail.web.backend.exemple.portail.web.backend.dto.LookupImportReport;
import portail.web.backend.exemple.portail.web.backend.entity.*;
import portail.web.backend.exemple.portail.web.backend.exception.BadRequestException;
import portail.web.backend.exemple.portail.web.backend.repository.*;
import portail.web.backend.exemple.portail.web.backend.service.LookupExcelImportService;
import portail.web.backend.exemple.portail.web.backend.service.LookupExcelImportService.OnDuplicate;
import portail.web.backend.exemple.portail.web.backend.service.LookupType;
import portail.web.backend.exemple.portail.web.backend.service.support.LookupCatalog;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * Tests unitaires de LookupExcelImportService avec un vrai LookupCatalog
 * (repositories mockés), pour couvrir aussi la normalisation des codes ICS.
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class LookupExcelImportServiceTest {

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

    private LookupExcelImportService service;

    @BeforeEach
    void setUp() {
        LookupCatalog catalog = new LookupCatalog(statutRepository, documentTypeRepository, normeCollectionRepository,
                industrialBranchRepository, productFamilyRepository, subFamilyRepository, filter1Repository,
                icsLevel1Repository, icsLevel2Repository, icsLevel3Repository);
        service = new LookupExcelImportService(catalog);

        when(statutRepository.findByCode(anyString())).thenReturn(Optional.empty());
        when(documentTypeRepository.findByCode(anyString())).thenReturn(Optional.empty());
        when(statutRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));
        when(documentTypeRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));
    }

    // ── Builder XLSX : nom d'onglet → lignes (la première est l'en-tête) ───

    private MockMultipartFile xlsx(Map<String, String[][]> sheets) throws IOException {
        try (Workbook wb = new XSSFWorkbook()) {
            for (Map.Entry<String, String[][]> entry : sheets.entrySet()) {
                Sheet sheet = wb.createSheet(entry.getKey());
                String[][] rows = entry.getValue();
                for (int r = 0; r < rows.length; r++) {
                    Row row = sheet.createRow(r);
                    for (int c = 0; c < rows[r].length; c++) {
                        if (rows[r][c] != null) row.createCell(c).setCellValue(rows[r][c]);
                    }
                }
            }
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            wb.write(out);
            return new MockMultipartFile("file", "lookups.xlsx",
                    "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet", out.toByteArray());
        }
    }

    private static Map<String, String[][]> one(String sheetName, String[]... rows) {
        Map<String, String[][]> map = new LinkedHashMap<>();
        map.put(sheetName, rows);
        return map;
    }

    private static final String[] HEADER = {"code", "name", "description", "parentCode"};

    // ── Tests ────────────────────────────────────────────────────────────────

    @Test
    void importAll_creeLesLignesDeChaqueOnglet() throws IOException {
        Map<String, String[][]> sheets = new LinkedHashMap<>();
        sheets.put("STATUT", new String[][]{HEADER, {"EN_VIGUEUR", "En vigueur", "desc", null}, {"ANNULEE", "Annulée", null, null}});
        sheets.put("Types de document", new String[][]{HEADER, {"NF", "Norme française", null, null}});

        LookupImportReport report = service.importFromExcel(xlsx(sheets), null, OnDuplicate.SKIP);

        assertEquals(3, report.totalRows());
        assertEquals(3, report.created());
        assertEquals(0, report.errors());
        assertEquals(2, report.sheets().size());
        verify(statutRepository, times(2)).save(any(Statut.class));
        verify(documentTypeRepository).save(any(DocumentType.class));
    }

    @Test
    void doublon_skip_neModifiePas() throws IOException {
        Statut existing = new Statut();
        existing.setCode("EN_VIGUEUR");
        existing.setName("Ancien nom");
        when(statutRepository.findByCode("EN_VIGUEUR")).thenReturn(Optional.of(existing));

        LookupImportReport report = service.importFromExcel(
                xlsx(one("STATUT", HEADER, new String[]{"EN_VIGUEUR", "Nouveau nom", null, null})), null, OnDuplicate.SKIP);

        assertEquals(1, report.skipped());
        assertEquals("Ancien nom", existing.getName());
        verify(statutRepository, never()).save(any());
    }

    @Test
    void doublon_update_metAJour() throws IOException {
        Statut existing = new Statut();
        existing.setCode("EN_VIGUEUR");
        existing.setName("Ancien nom");
        when(statutRepository.findByCode("EN_VIGUEUR")).thenReturn(Optional.of(existing));

        LookupImportReport report = service.importFromExcel(
                xlsx(one("STATUT", HEADER, new String[]{"EN_VIGUEUR", "Nouveau nom", null, null})), null, OnDuplicate.UPDATE);

        assertEquals(1, report.updated());
        assertEquals("Nouveau nom", existing.getName());
        verify(statutRepository).save(existing);
    }

    @Test
    void ligneInvalide_estSignaleeEtLesAutresContinuent() throws IOException {
        LookupImportReport report = service.importFromExcel(xlsx(one("STATUT", HEADER,
                new String[]{"A", "Valide", null, null},
                new String[]{"B", null, "nom manquant", null},
                new String[]{"C", "Valide aussi", null, null})), null, OnDuplicate.SKIP);

        assertEquals(3, report.totalRows());
        assertEquals(2, report.created());
        assertEquals(1, report.errors());
        assertEquals(3, report.rowErrors().get(0).row());
        assertEquals("B", report.rowErrors().get(0).code());
    }

    @Test
    void typeUnique_utiliseLaPremiereFeuilleQuelQueSoitSonNom() throws IOException {
        LookupImportReport report = service.importFromExcel(
                xlsx(one("Feuil1", new String[]{"Code", "Nom"}, new String[]{"NF", "Norme française"})),
                LookupType.DOCUMENT_TYPE, OnDuplicate.SKIP);

        assertEquals(1, report.created());
        verify(documentTypeRepository).save(any(DocumentType.class));
    }

    @Test
    void aucunOngletReconnu_leveBadRequest() throws IOException {
        MockMultipartFile file = xlsx(one("Feuil1", HEADER, new String[]{"A", "B", null, null}));
        assertThrows(BadRequestException.class, () -> service.importFromExcel(file, null, OnDuplicate.SKIP));
    }

    @Test
    void fichierNonXlsx_leveBadRequest() {
        MockMultipartFile file = new MockMultipartFile("file", "data.csv", "text/csv", "a,b".getBytes());
        assertThrows(BadRequestException.class, () -> service.importFromExcel(file, null, OnDuplicate.SKIP));
    }

    @Test
    void ics_parentsCreesAvantEnfants_memeSiOngletsDansLeDesordre() throws IOException {
        // Base en mémoire pour les niveaux ICS
        Map<String, IcsLevel1> level1 = new HashMap<>();
        Map<Long, IcsLevel1> level1ById = new HashMap<>();
        Map<String, IcsLevel2> level2 = new HashMap<>();
        AtomicLong ids = new AtomicLong();

        when(icsLevel1Repository.findByCode(anyString())).thenAnswer(inv -> Optional.ofNullable(level1.get(inv.<String>getArgument(0))));
        when(icsLevel1Repository.findById(anyLong())).thenAnswer(inv -> Optional.ofNullable(level1ById.get(inv.<Long>getArgument(0))));
        when(icsLevel1Repository.save(any())).thenAnswer(inv -> {
            IcsLevel1 e = inv.getArgument(0);
            ReflectionTestUtils.setField(e, "id", ids.incrementAndGet());
            level1.put(e.getCode(), e);
            level1ById.put(e.getId(), e);
            return e;
        });
        when(icsLevel2Repository.findByCode(anyString())).thenAnswer(inv -> Optional.ofNullable(level2.get(inv.<String>getArgument(0))));
        when(icsLevel2Repository.save(any())).thenAnswer(inv -> {
            IcsLevel2 e = inv.getArgument(0);
            level2.put(e.getCode(), e);
            return e;
        });

        // L'onglet niveau 2 est placé AVANT le niveau 1 dans le classeur
        Map<String, String[][]> sheets = new LinkedHashMap<>();
        sheets.put("ICS_LEVEL2", new String[][]{HEADER,
                {"01.020", "Terminologie", null, null},   // parent déduit du code complet
                {"40", "Unités", null, "01"}});            // suffixe + parentCode
        sheets.put("ICS_LEVEL1", new String[][]{HEADER, {"01", "Généralités", null, null}});

        LookupImportReport report = service.importFromExcel(xlsx(sheets), null, OnDuplicate.SKIP);

        assertEquals(0, report.errors(), () -> report.rowErrors().toString());
        assertEquals(3, report.created());
        assertEquals("ICS_LEVEL1", report.sheets().get(0).type());
        assertTrue(level2.containsKey("01.020"));
        assertTrue(level2.containsKey("01.40"));
        assertSame(level1.get("01"), level2.get("01.020").getIcsLevel1());
    }

    @Test
    void ics_parentIntrouvable_estSignale() throws IOException {
        when(icsLevel1Repository.findByCode(anyString())).thenReturn(Optional.empty());

        LookupImportReport report = service.importFromExcel(
                xlsx(one("ICS_LEVEL2", HEADER, new String[]{"99.010", "Inconnu", null, null})), null, OnDuplicate.SKIP);

        assertEquals(1, report.errors());
        assertTrue(report.rowErrors().get(0).message().contains("introuvable"));
        verify(icsLevel2Repository, never()).save(any());
    }
}
