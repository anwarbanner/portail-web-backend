package portail.web.backend.exemple.portail.web.backend.controller;

import io.swagger.v3.oas.annotations.Operation;
import org.springframework.http.MediaType;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;
import portail.web.backend.exemple.portail.web.backend.dto.LookupImportReport;
import portail.web.backend.exemple.portail.web.backend.service.LookupExcelImportService;
import portail.web.backend.exemple.portail.web.backend.service.LookupExcelImportService.OnDuplicate;
import portail.web.backend.exemple.portail.web.backend.service.LookupType;

@RestController
@RequestMapping("/api/lookups")
public class LookupImportController {

    private final LookupExcelImportService importService;

    public LookupImportController(LookupExcelImportService importService) {
        this.importService = importService;
    }

    @Operation(summary = "Import Excel de tous les compléments de norme (un onglet par type)")
    @PostMapping(value = "/import/excel", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    @PreAuthorize("hasAuthority('ROLE_ADMIN')")
    public LookupImportReport importAll(
            @RequestParam("file") MultipartFile file,
            @RequestParam(value = "onDuplicate", defaultValue = "SKIP") OnDuplicate onDuplicate
    ) {
        return importService.importFromExcel(file, null, onDuplicate);
    }

    @Operation(summary = "Import Excel d'un seul type de complément de norme")
    @PostMapping(value = "/{type}/import/excel", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    @PreAuthorize("hasAuthority('ROLE_ADMIN')")
    public LookupImportReport importOne(
            @PathVariable LookupType type,
            @RequestParam("file") MultipartFile file,
            @RequestParam(value = "onDuplicate", defaultValue = "SKIP") OnDuplicate onDuplicate
    ) {
        return importService.importFromExcel(file, type, onDuplicate);
    }
}
