package portail.web.backend.exemple.portail.web.backend.service;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;
import portail.web.backend.exemple.portail.web.backend.dto.NormePdfImportReport;
import portail.web.backend.exemple.portail.web.backend.dto.NormePdfImportReport.FileError;
import portail.web.backend.exemple.portail.web.backend.exception.BadRequestException;
import portail.web.backend.exemple.portail.web.backend.repository.NormeRepository;
import portail.web.backend.exemple.portail.web.backend.repository.NormeRepository.PdfIndexView;

import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.stream.Collectors;
import java.util.zip.ZipEntry;
import java.util.zip.ZipException;
import java.util.zip.ZipFile;

/**
 * Import en masse des PDF de normes depuis une archive ZIP.
 *
 * <p>Chaque PDF est associé à une norme :
 * <ol>
 *   <li>par la colonne {@code pdfFichier} de l'import Excel (nom de fichier, insensible à la casse) ;</li>
 *   <li>sinon par la référence : {@code ISO-9001-2015.pdf} correspond à {@code ISO 9001:2015}
 *       (comparaison sur les lettres et chiffres uniquement).</li>
 * </ol>
 *
 * <p>Protections : nombre de fichiers, taille par PDF et taille totale décompressée limités,
 * vérification de la signature {@code %PDF-}, noms du ZIP jamais utilisés comme chemin sur le disque
 * (le stockage renomme en {@code norme-{id}-{uuid}.pdf}). Chaque PDF est enregistré dans sa propre
 * transaction : un fichier en erreur n'annule pas les autres.
 */
@Service
public class NormePdfZipImportService {

    public enum OnExisting { SKIP, REPLACE }

    private static final byte[] PDF_MAGIC = "%PDF-".getBytes(StandardCharsets.US_ASCII);
    private static final int SAMPLE_LIMIT = 200;
    private static final Set<String> SYSTEM_FILES = Set.of("thumbs.db", "desktop.ini", ".ds_store");

    private final NormeRepository normeRepository;
    private final NormeService normeService;
    private final long maxFileBytes;
    private final long maxTotalBytes;
    private final int maxEntries;

    public NormePdfZipImportService(NormeRepository normeRepository,
                                    NormeService normeService,
                                    @Value("${app.import.pdf.max-file-size-mb:50}") long maxFileMb,
                                    @Value("${app.import.pdf.max-total-size-mb:4096}") long maxTotalMb,
                                    @Value("${app.import.pdf.max-entries:5000}") int maxEntries) {
        this.normeRepository = normeRepository;
        this.normeService = normeService;
        this.maxFileBytes = maxFileMb * 1024 * 1024;
        this.maxTotalBytes = maxTotalMb * 1024 * 1024;
        this.maxEntries = maxEntries;
    }

    public NormePdfImportReport importZip(MultipartFile file, OnExisting onExisting) {
        validateFile(file);

        Path zipPath = null;
        try {
            zipPath = Files.createTempFile("normes-pdf-", ".zip");
            try (InputStream in = file.getInputStream()) {
                Files.copy(in, zipPath, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            }
            return importZipFile(zipPath, onExisting);
        } catch (IOException ex) {
            throw new BadRequestException("Impossible de lire l'archive ZIP : " + ex.getMessage());
        } finally {
            deleteQuietly(zipPath);
        }
    }

    // ── Lecture de l'archive ────────────────────────────────────────────────

    private NormePdfImportReport importZipFile(Path zipPath, OnExisting onExisting) throws IOException {
        try (ZipFile zip = openZip(zipPath)) {
            List<? extends ZipEntry> entries = Collections.list(zip.entries());
            if (entries.size() > maxEntries) {
                throw new BadRequestException("L'archive contient trop de fichiers (" + entries.size()
                        + ", maximum " + maxEntries + ").");
            }
            entries.sort(Comparator.comparing(ZipEntry::getName));

            Index index = buildIndex();
            Run run = new Run();

            for (ZipEntry entry : entries) {
                if (entry.isDirectory()) continue;
                String name = baseName(entry.getName());
                if (isSystemFile(entry.getName(), name)) continue;

                if (!name.toLowerCase(Locale.ROOT).endsWith(".pdf")) {
                    run.ignored.add(name);
                    continue;
                }
                run.totalFiles++;
                processPdf(zip, entry, name, index, onExisting, run);
            }

            List<String> withoutPdf = normeRepository.findPdfIndex().stream()
                    .filter(n -> n.getPdfPath() == null)
                    .map(PdfIndexView::getReference)
                    .sorted()
                    .toList();

            return new NormePdfImportReport(run.totalFiles, run.attached, run.replaced, run.skipped,
                    run.errors.size(), run.errors, run.orphans, run.ignored,
                    withoutPdf.size(), withoutPdf.stream().limit(SAMPLE_LIMIT).toList());
        }
    }

    /** Les ZIP Windows anciens encodent les noms en CP437 sans le drapeau UTF-8 : on réessaie dans ce cas. */
    private ZipFile openZip(Path zipPath) throws IOException {
        ZipFile zip = null;
        try {
            zip = new ZipFile(zipPath.toFile(), StandardCharsets.UTF_8);
            Collections.list(zip.entries()).forEach(ZipEntry::getName);
            return zip;
        } catch (ZipException | IllegalArgumentException utf8Failure) {
            if (zip != null) zip.close();
            try {
                // CP437 accepte tous les octets : si ça échoue encore, l'archive est réellement corrompue
                return new ZipFile(zipPath.toFile(), Charset.forName("IBM437"));
            } catch (ZipException corrupt) {
                throw new BadRequestException("Archive ZIP invalide ou corrompue.");
            }
        }
    }

    private void processPdf(ZipFile zip, ZipEntry entry, String name, Index index, OnExisting onExisting, Run run) {
        String key = name.toLowerCase(Locale.ROOT);
        if (!run.seenNames.add(key)) {
            run.errors.add(new FileError(name, "", "Fichier en double dans l'archive (même nom dans un autre dossier)"));
            return;
        }

        List<PdfIndexView> matches = index.bySourceName.getOrDefault(key, List.of());
        if (matches.isEmpty()) {
            matches = index.byReference.getOrDefault(referenceKey(stripPdfExtension(name)), List.of());
        }
        if (matches.isEmpty()) {
            run.orphans.add(name);
            return;
        }
        if (matches.size() > 1) {
            run.errors.add(new FileError(name, "", "Plusieurs normes correspondent : "
                    + matches.stream().map(PdfIndexView::getReference).collect(Collectors.joining(", "))));
            return;
        }

        PdfIndexView norme = matches.get(0);
        if (!run.usedNormes.add(norme.getId())) {
            run.errors.add(new FileError(name, norme.getReference(), "Un autre PDF de l'archive a déjà été associé à cette norme"));
            return;
        }

        boolean hadPdf = norme.getPdfPath() != null;
        if (hadPdf && onExisting == OnExisting.SKIP) {
            run.skipped++;
            return;
        }

        Path tempPdf = null;
        try {
            tempPdf = Files.createTempFile("norme-pdf-", ".pdf");
            long written = extractPdf(zip, entry, tempPdf, run);
            run.totalBytes += written;
            normeService.attachPdf(norme.getId(), tempPdf, name);
            if (hadPdf) run.replaced++; else run.attached++;
        } catch (BadRequestException ex) {
            run.errors.add(new FileError(name, norme.getReference(), ex.getMessage()));
        } catch (IOException | RuntimeException ex) {
            run.errors.add(new FileError(name, norme.getReference(), "Échec de l'enregistrement : " + ex.getMessage()));
        } finally {
            deleteQuietly(tempPdf);
        }
    }

    /** Copie l'entrée vers un fichier temporaire en vérifiant la signature PDF et les limites de taille. */
    private long extractPdf(ZipFile zip, ZipEntry entry, Path target, Run run) throws IOException {
        long remainingTotal = maxTotalBytes - run.totalBytes;
        try (InputStream raw = zip.getInputStream(entry);
             BufferedInputStream in = new BufferedInputStream(raw);
             OutputStream out = Files.newOutputStream(target)) {

            in.mark(PDF_MAGIC.length);
            byte[] head = in.readNBytes(PDF_MAGIC.length);
            if (!Arrays.equals(head, PDF_MAGIC)) {
                throw new BadRequestException("Ce fichier n'est pas un PDF valide (signature %PDF- absente)");
            }
            in.reset();

            byte[] buffer = new byte[64 * 1024];
            long total = 0;
            int read;
            while ((read = in.read(buffer)) != -1) {
                total += read;
                if (total > maxFileBytes) {
                    throw new BadRequestException("PDF trop volumineux (maximum " + (maxFileBytes / (1024 * 1024)) + " Mo)");
                }
                if (total > remainingTotal) {
                    throw new BadRequestException("Taille totale décompressée de l'archive dépassée ("
                            + (maxTotalBytes / (1024 * 1024)) + " Mo)");
                }
                out.write(buffer, 0, read);
            }
            return total;
        }
    }

    // ── Correspondance PDF ↔ norme ──────────────────────────────────────────

    private record Index(Map<String, List<PdfIndexView>> bySourceName, Map<String, List<PdfIndexView>> byReference) {}

    private Index buildIndex() {
        Map<String, List<PdfIndexView>> bySource = new HashMap<>();
        Map<String, List<PdfIndexView>> byReference = new HashMap<>();
        for (PdfIndexView norme : normeRepository.findPdfIndex()) {
            if (norme.getPdfSourceName() != null && !norme.getPdfSourceName().isBlank()) {
                bySource.computeIfAbsent(norme.getPdfSourceName().trim().toLowerCase(Locale.ROOT), k -> new ArrayList<>()).add(norme);
            }
            String refKey = referenceKey(norme.getReference());
            if (!refKey.isEmpty()) {
                byReference.computeIfAbsent(refKey, k -> new ArrayList<>()).add(norme);
            }
        }
        return new Index(bySource, byReference);
    }

    /** Clé de comparaison d'une référence : lettres et chiffres en majuscules ("ISO 9001:2015" → "ISO90012015"). */
    public static String referenceKey(String value) {
        if (value == null) return "";
        String ascii = java.text.Normalizer.normalize(value, java.text.Normalizer.Form.NFD).replaceAll("\\p{M}", "");
        return ascii.toUpperCase(Locale.ROOT).replaceAll("[^A-Z0-9]", "");
    }

    private static String stripPdfExtension(String name) {
        return name.toLowerCase(Locale.ROOT).endsWith(".pdf") ? name.substring(0, name.length() - 4) : name;
    }

    private static String baseName(String entryName) {
        String normalized = entryName.replace('\\', '/');
        return normalized.substring(normalized.lastIndexOf('/') + 1).trim();
    }

    private static boolean isSystemFile(String entryName, String baseName) {
        String lower = baseName.toLowerCase(Locale.ROOT);
        return baseName.isEmpty()
                || entryName.startsWith("__MACOSX/") || entryName.contains("/__MACOSX/")
                || lower.startsWith(".") || lower.startsWith("~$")
                || SYSTEM_FILES.contains(lower);
    }

    // ── Divers ──────────────────────────────────────────────────────────────

    private static final class Run {
        int totalFiles, attached, replaced, skipped;
        long totalBytes;
        final List<FileError> errors = new ArrayList<>();
        final List<String> orphans = new ArrayList<>();
        final List<String> ignored = new ArrayList<>();
        final Set<String> seenNames = new HashSet<>();
        final Set<Long> usedNormes = new HashSet<>();
    }

    private void validateFile(MultipartFile file) {
        if (file == null || file.isEmpty()) {
            throw new BadRequestException("Le fichier est vide.");
        }
        String name = file.getOriginalFilename();
        if (name == null || !name.toLowerCase(Locale.ROOT).endsWith(".zip")) {
            throw new BadRequestException("Seules les archives .zip sont acceptées.");
        }
    }

    private static void deleteQuietly(Path path) {
        if (path == null) return;
        try {
            Files.deleteIfExists(path);
        } catch (IOException ignored) {
            // fichier temporaire : sera nettoyé par le système
        }
    }
}
