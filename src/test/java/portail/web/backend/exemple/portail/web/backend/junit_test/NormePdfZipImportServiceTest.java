package portail.web.backend.exemple.portail.web.backend.junit_test;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.mock.web.MockMultipartFile;
import portail.web.backend.exemple.portail.web.backend.dto.NormePdfImportReport;
import portail.web.backend.exemple.portail.web.backend.exception.BadRequestException;
import portail.web.backend.exemple.portail.web.backend.repository.NormeRepository;
import portail.web.backend.exemple.portail.web.backend.repository.NormeRepository.PdfIndexView;
import portail.web.backend.exemple.portail.web.backend.service.NormePdfZipImportService;
import portail.web.backend.exemple.portail.web.backend.service.NormePdfZipImportService.OnExisting;
import portail.web.backend.exemple.portail.web.backend.service.NormeService;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class NormePdfZipImportServiceTest {

    @Mock NormeRepository normeRepository;
    @Mock NormeService normeService;

    private record Ref(Long id, String reference, String pdfSourceName, String pdfPath) implements PdfIndexView {
        public Long getId() { return id; }
        public String getReference() { return reference; }
        public String getPdfSourceName() { return pdfSourceName; }
        public String getPdfPath() { return pdfPath; }
    }

    private static final byte[] PDF = "%PDF-1.7\n1 0 obj\n<<>>\nendobj\n%%EOF".getBytes(StandardCharsets.US_ASCII);

    private NormePdfZipImportService service(long maxFileMb) {
        return new NormePdfZipImportService(normeRepository, normeService, maxFileMb, 4096, 5000);
    }

    private NormePdfZipImportService service() {
        return service(50);
    }

    private void normes(Ref... refs) {
        when(normeRepository.findPdfIndex()).thenReturn(Arrays.asList(refs));
    }

    private MockMultipartFile zip(Map<String, byte[]> files) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (ZipOutputStream zos = new ZipOutputStream(out, StandardCharsets.UTF_8)) {
            for (Map.Entry<String, byte[]> f : files.entrySet()) {
                zos.putNextEntry(new ZipEntry(f.getKey()));
                zos.write(f.getValue());
                zos.closeEntry();
            }
        }
        return new MockMultipartFile("file", "pdfs.zip", "application/zip", out.toByteArray());
    }

    private static Map<String, byte[]> files(Object... nameThenBytes) {
        Map<String, byte[]> map = new LinkedHashMap<>();
        for (int i = 0; i < nameThenBytes.length; i += 2) {
            map.put((String) nameThenBytes[i], (byte[]) nameThenBytes[i + 1]);
        }
        return map;
    }

    // ── Correspondance ───────────────────────────────────────────────────────

    @Test
    void associeParColonnePdfFichier_insensibleALaCasse_etAuxDossiers() throws IOException {
        normes(new Ref(1L, "ISO 9001:2015", "ISO-9001-2015.pdf", null));

        NormePdfImportReport report = service().importZip(
                zip(files("dossier/sous-dossier/iso-9001-2015.PDF", PDF)), OnExisting.SKIP);

        assertEquals(1, report.totalFiles());
        assertEquals(1, report.attached());
        verify(normeService).attachPdf(eq(1L), any(Path.class), eq("iso-9001-2015.PDF"));
    }

    @Test
    void associeParReference_quandPasDePdfFichier() throws IOException {
        normes(new Ref(7L, "NF EN 1090-1", null, null));

        NormePdfImportReport report = service().importZip(zip(files("NF_EN_1090_1.pdf", PDF)), OnExisting.SKIP);

        assertEquals(1, report.attached());
        verify(normeService).attachPdf(eq(7L), any(Path.class), eq("NF_EN_1090_1.pdf"));
    }

    @Test
    void leFichierTemporaireTransmisContientLePdf() throws IOException {
        normes(new Ref(1L, "ISO-1", null, null));
        List<byte[]> received = new ArrayList<>();
        when(normeService.attachPdf(anyLong(), any(Path.class), anyString())).thenAnswer(inv -> {
            received.add(Files.readAllBytes(inv.<Path>getArgument(1)));
            return null;
        });

        service().importZip(zip(files("ISO-1.pdf", PDF)), OnExisting.SKIP);

        assertArrayEquals(PDF, received.get(0));
    }

    @Test
    void pdfSansNormeCorrespondante_estOrphelin() throws IOException {
        normes(new Ref(1L, "ISO-1", null, null));

        NormePdfImportReport report = service().importZip(zip(files("inconnu.pdf", PDF)), OnExisting.SKIP);

        assertEquals(List.of("inconnu.pdf"), report.orphanFiles());
        assertEquals(0, report.attached());
        verify(normeService, never()).attachPdf(anyLong(), any(), any());
    }

    @Test
    void correspondanceAmbigue_estUneErreur() throws IOException {
        normes(new Ref(1L, "ISO-1", "commun.pdf", null), new Ref(2L, "ISO-2", "commun.pdf", null));

        NormePdfImportReport report = service().importZip(zip(files("commun.pdf", PDF)), OnExisting.SKIP);

        assertEquals(1, report.errors());
        assertTrue(report.fileErrors().get(0).message().contains("Plusieurs normes"));
        verify(normeService, never()).attachPdf(anyLong(), any(), any());
    }

    // ── PDF existant ─────────────────────────────────────────────────────────

    @Test
    void normeAvecPdf_modeSkip_estIgnoree() throws IOException {
        normes(new Ref(1L, "ISO-1", null, "norme-1-abc.pdf"));

        NormePdfImportReport report = service().importZip(zip(files("ISO-1.pdf", PDF)), OnExisting.SKIP);

        assertEquals(1, report.skipped());
        verify(normeService, never()).attachPdf(anyLong(), any(), any());
    }

    @Test
    void normeAvecPdf_modeReplace_estRemplacee() throws IOException {
        normes(new Ref(1L, "ISO-1", null, "norme-1-abc.pdf"));

        NormePdfImportReport report = service().importZip(zip(files("ISO-1.pdf", PDF)), OnExisting.REPLACE);

        assertEquals(1, report.replaced());
        assertEquals(0, report.attached());
        verify(normeService).attachPdf(eq(1L), any(Path.class), eq("ISO-1.pdf"));
    }

    // ── Fichiers refusés ou ignorés ──────────────────────────────────────────

    @Test
    void fauxPdf_sansSignature_estRefuse() throws IOException {
        normes(new Ref(1L, "ISO-1", null, null));

        NormePdfImportReport report = service().importZip(
                zip(files("ISO-1.pdf", "MZ pas un pdf".getBytes(StandardCharsets.US_ASCII))), OnExisting.SKIP);

        assertEquals(1, report.errors());
        assertTrue(report.fileErrors().get(0).message().contains("pas un PDF"));
        verify(normeService, never()).attachPdf(anyLong(), any(), any());
    }

    @Test
    void pdfTropGros_estRefuse_etLesAutresContinuent() throws IOException {
        normes(new Ref(1L, "GROS", null, null), new Ref(2L, "PETIT", null, null));
        byte[] big = new byte[(int) (1.5 * 1024 * 1024)];
        System.arraycopy(PDF, 0, big, 0, PDF.length);

        NormePdfImportReport report = service(1).importZip(zip(files("GROS.pdf", big, "PETIT.pdf", PDF)), OnExisting.SKIP);

        assertEquals(1, report.errors());
        assertEquals("GROS.pdf", report.fileErrors().get(0).file());
        assertEquals(1, report.attached());
        verify(normeService).attachPdf(eq(2L), any(Path.class), anyString());
        verify(normeService, never()).attachPdf(eq(1L), any(), any());
    }

    @Test
    void fichiersNonPdf_etFichiersSysteme_sontIgnores() throws IOException {
        normes(new Ref(1L, "ISO-1", null, null));

        NormePdfImportReport report = service().importZip(zip(files(
                "normes.xlsx", new byte[]{1, 2},
                "__MACOSX/._ISO-1.pdf", PDF,
                "Thumbs.db", new byte[]{0},
                "ISO-1.pdf", PDF)), OnExisting.SKIP);

        assertEquals(1, report.totalFiles());
        assertEquals(List.of("normes.xlsx"), report.ignoredFiles());
        assertEquals(1, report.attached());
    }

    @Test
    void memeNomDansDeuxDossiers_leSecondEstRefuse() throws IOException {
        normes(new Ref(1L, "ISO-1", null, null));

        NormePdfImportReport report = service().importZip(zip(files("a/ISO-1.pdf", PDF, "b/ISO-1.pdf", PDF)), OnExisting.SKIP);

        assertEquals(1, report.attached());
        assertEquals(1, report.errors());
        assertTrue(report.fileErrors().get(0).message().contains("double"));
    }

    @Test
    void erreurEnregistrement_estSignaleeSansBloquerLesAutres() throws IOException {
        normes(new Ref(1L, "A", null, null), new Ref(2L, "B", null, null));
        when(normeService.attachPdf(eq(1L), any(Path.class), anyString())).thenThrow(new RuntimeException("disque plein"));

        NormePdfImportReport report = service().importZip(zip(files("A.pdf", PDF, "B.pdf", PDF)), OnExisting.SKIP);

        assertEquals(1, report.attached());
        assertEquals(1, report.errors());
        assertTrue(report.fileErrors().get(0).message().contains("disque plein"));
    }

    @Test
    void rapport_listeLesNormesSansPdf() throws IOException {
        normes(new Ref(1L, "AVEC", null, "x.pdf"), new Ref(2L, "SANS", null, null));

        NormePdfImportReport report = service().importZip(zip(files("autre.pdf", PDF)), OnExisting.SKIP);

        assertEquals(1, report.normesWithoutPdf());
        assertEquals(List.of("SANS"), report.normesWithoutPdfSample());
    }

    // ── Validation de l'archive ──────────────────────────────────────────────

    @Test
    void fichierNonZip_leveBadRequest() {
        MockMultipartFile file = new MockMultipartFile("file", "pdfs.rar", "application/x-rar", new byte[]{1});
        assertThrows(BadRequestException.class, () -> service().importZip(file, OnExisting.SKIP));
    }

    @Test
    void zipCorrompu_leveBadRequest() {
        MockMultipartFile file = new MockMultipartFile("file", "pdfs.zip", "application/zip",
                "ceci n'est pas un zip".getBytes(StandardCharsets.UTF_8));
        assertThrows(BadRequestException.class, () -> service().importZip(file, OnExisting.SKIP));
    }

    @Test
    void tropDeFichiers_leveBadRequest() throws IOException {
        normes();
        NormePdfZipImportService limited = new NormePdfZipImportService(normeRepository, normeService, 50, 4096, 2);
        MockMultipartFile file = zip(files("a.pdf", PDF, "b.pdf", PDF, "c.pdf", PDF));
        assertThrows(BadRequestException.class, () -> limited.importZip(file, OnExisting.SKIP));
    }

    @Test
    void referenceKey_ignoreLaPonctuationEtLesAccents() {
        assertEquals("ISO90012015", NormePdfZipImportService.referenceKey("ISO 9001:2015"));
        assertEquals("ISO90012015", NormePdfZipImportService.referenceKey("iso-9001_2015"));
        assertEquals("NFE12", NormePdfZipImportService.referenceKey("NF É 1/2"));
    }
}
