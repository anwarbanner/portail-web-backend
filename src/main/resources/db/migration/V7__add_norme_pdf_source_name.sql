-- Nom du fichier PDF attendu pour la norme (colonne "pdfFichier" de l'import Excel).
-- Sert à associer automatiquement les PDF d'une archive ZIP à leur norme.
ALTER TABLE normes
    ADD COLUMN IF NOT EXISTS pdf_source_name VARCHAR(255);

CREATE INDEX IF NOT EXISTS idx_normes_pdf_source_name ON normes (LOWER(pdf_source_name));
