package portail.web.backend.exemple.portail.web.backend.dto;

import java.util.List;

public record LookupImportReport(
        int totalRows,
        int created,
        int updated,
        int skipped,
        int errors,
        List<SheetSummary> sheets,
        List<LookupImportRowError> rowErrors
) {
    public record SheetSummary(String type, String sheetName, int totalRows, int created, int updated, int skipped, int errors) {}

    public record LookupImportRowError(String type, int row, String code, String message) {}
}
