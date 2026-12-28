package portail.web.backend.exemple.portail.web.backend.repository;

import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.domain.Specification;
import org.springframework.data.jpa.repository.EntityGraph;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.JpaSpecificationExecutor;
import portail.web.backend.exemple.portail.web.backend.entity.Norme;

import java.util.Optional;

public interface NormeRepository extends JpaRepository<Norme, Long>, JpaSpecificationExecutor<Norme> {
    boolean existsByReference(String reference);

    /** Vue légère utilisée par l'import ZIP des PDF (évite de charger les relations). */
    interface PdfIndexView {
        Long getId();
        String getReference();
        String getPdfSourceName();
        String getPdfPath();
    }

    @org.springframework.data.jpa.repository.Query(
            "select n.id as id, n.reference as reference, n.pdfSourceName as pdfSourceName, n.pdfPath as pdfPath from Norme n")
    java.util.List<PdfIndexView> findPdfIndex();
    Optional<Norme> findByReference(String reference);

    @EntityGraph(attributePaths = {
        "statut", "documentType", "collection", "industrialBranch",
        "productFamily", "subFamily", "filter1",
        "icsLevel1", "icsLevel2", "icsLevel3"
    })
    Page<Norme> findAll(Pageable pageable);

    @EntityGraph(attributePaths = {
        "statut", "documentType", "collection", "industrialBranch",
        "productFamily", "subFamily", "filter1",
        "icsLevel1", "icsLevel2", "icsLevel3"
    })
    Optional<Norme> findById(Long id);

    @EntityGraph(attributePaths = {
        "statut", "documentType", "collection", "industrialBranch",
        "productFamily", "subFamily", "filter1",
        "icsLevel1", "icsLevel2", "icsLevel3"
    })
    Page<Norme> findAll(Specification<Norme> spec, Pageable pageable);
}

