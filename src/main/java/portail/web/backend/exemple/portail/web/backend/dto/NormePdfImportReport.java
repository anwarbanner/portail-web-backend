package portail.web.backend.exemple.portail.web.backend.dto;

import java.util.List;

/**
 * Rapport de l'import ZIP des PDF de normes.
 *
 * @param totalFiles        nombre de PDF trouvés dans l'archive
 * @param attached          PDF associés à une norme qui n'en avait pas
 * @param replaced          PDF qui ont remplacé un PDF existant (mode REPLACE)
 * @param skipped           PDF non importés car la norme avait déjà un PDF (mode SKIP)
 * @param errors            fichiers refusés (pas un vrai PDF, trop gros, correspondance ambiguë…)
 * @param orphanFiles       PDF pour lesquels aucune norme ne correspond
 * @param ignoredFiles      fichiers ignorés car ce ne sont pas des PDF (ex. l'Excel, Thumbs.db)
 * @param normesWithoutPdf  nombre de normes qui n'ont toujours pas de PDF après l'import
 * @param normesWithoutPdfSample au plus 200 références de normes sans PDF
 */
public record NormePdfImportReport(
        int totalFiles,
        int attached,
        int replaced,
        int skipped,
        int errors,
        List<FileError> fileErrors,
        List<String> orphanFiles,
        List<String> ignoredFiles,
        int normesWithoutPdf,
        List<String> normesWithoutPdfSample
) {
    public record FileError(String file, String reference, String message) {}
}
