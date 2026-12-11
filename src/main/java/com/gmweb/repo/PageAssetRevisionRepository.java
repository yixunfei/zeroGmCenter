package com.gmweb.repo;

import com.gmweb.model.PageAssetRevision;
import java.util.List;
import java.util.Optional;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;

public interface PageAssetRevisionRepository extends JpaRepository<PageAssetRevision, Long> {
  Optional<PageAssetRevision> findByAssetIdAndRevision(long assetId, long revision);
  List<PageAssetRevision> findByAssetIdOrderByRevisionDesc(long assetId, Pageable page);
}
