package portail.web.backend.exemple.portail.web.backend.dto;

import java.util.List;

/**
 * @param createdLookups compléments de norme créés automatiquement pendant l'import
 *                       (option autoCreateLookups), dans l'ordre de création
 */
public record NormeImportReport(
        int totalRows,
        int created,
        int updated,
        int skipped,
        int errors,
        List<NormeImportRowError> rowErrors,
        List<CreatedLookup> createdLookups
) {
    public NormeImportReport(int totalRows, int created, int updated, int skipped, int errors,
                             List<NormeImportRowError> rowErrors) {
        this(totalRows, created, updated, skipped, errors, rowErrors, List.of());
    }

    public record NormeImportRowError(int row, String reference, String message) {}

    public record CreatedLookup(String type, String code, String name) {}
}
