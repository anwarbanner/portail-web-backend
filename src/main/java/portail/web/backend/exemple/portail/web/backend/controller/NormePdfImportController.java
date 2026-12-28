package portail.web.backend.exemple.portail.web.backend.controller;

import io.swagger.v3.oas.annotations.Operation;
import org.springframework.http.MediaType;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;
import portail.web.backend.exemple.portail.web.backend.dto.NormePdfImportReport;
import portail.web.backend.exemple.portail.web.backend.service.NormePdfZipImportService;
import portail.web.backend.exemple.portail.web.backend.service.NormePdfZipImportService.OnExisting;

@RestController
@RequestMapping("/api/normes")
public class NormePdfImportController {

    private final NormePdfZipImportService zipImportService;

    public NormePdfImportController(NormePdfZipImportService zipImportService) {
        this.zipImportService = zipImportService;
    }

    @Operation(summary = "Import en masse des PDF de normes depuis une archive ZIP",
            description = "Chaque PDF est associé par la colonne pdfFichier de l'Excel, sinon par la référence. "
                    + "onExisting=SKIP (défaut) garde les PDF déjà présents, REPLACE les remplace.")
    @PostMapping(value = "/import/pdfs", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    @PreAuthorize("hasRole('ADMIN')")
    public NormePdfImportReport importPdfs(
            @RequestParam("file") MultipartFile file,
            @RequestParam(value = "onExisting", defaultValue = "SKIP") OnExisting onExisting
    ) {
        return zipImportService.importZip(file, onExisting);
    }
}
