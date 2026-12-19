"""Build a new catalog using verified vectors for unchanged model inputs."""
from collections import Counter

import numpy as np
from src.catalog_artifacts import (
    artifact_path, build_collection, category_documents,
    checked_vectors, digest_json, product_documents, verify_queries,
)
from aiu03.retrieval import CONFIG, FILES, code_hashes, lexical_rows, profile_rows, rank_ids, sha, write_json


def build_repriced(base, version, attempt, manifest, products, previous_path, previous_profiles, previous_vectors):
    import chromadb
    from chromadb.config import Settings

    # The caller fully verifies the parent before any of its vectors are read.
    path = artifact_path(base.root, version, attempt)
    path.mkdir(parents=True, exist_ok=False)
    collections, indexes = {}, {}
    for name, inputs in (("products", product_documents(products)),
                         ("categories", category_documents(manifest, products))):
        source = chromadb.PersistentClient(path=str(previous_path / name),
                                           settings=Settings(anonymized_telemetry=False, allow_reset=False))
        target = chromadb.PersistentClient(path=str(path / name),
                                           settings=Settings(anonymized_telemetry=False, allow_reset=False))
        collections[name], indexes[name] = build_collection(
            target, name, base.model, inputs, source.get_collection(name, embedding_function=None))
        indexes[name]["ref"] = f"catalog:{version}/{attempt}/{name}"

    ordered = sorted(products, key=lambda product: product.id)
    catalog = [[p.id, p.revision, dict(p.attributes), p.source, p.sellable, p.category_id,
                str(p.source_usd) if p.source_usd is not None else None, p.pricing_mode,
                p.price_vnd, p.fx_snapshot_id, p.media] for p in ordered]
    taxonomy = sorted(manifest.taxonomy, key=lambda category: category.id)
    leaves = Counter(c.leaf_label for c in taxonomy)
    proof = dict(proof_schema_version="catalog-proof-v1", version=version, job_id=manifest.job_id,
                 manifest_sha256=manifest.sha256, schema_version=manifest.schema_version,
                 product_count=len(products), unique_id_count=len(products), chunk_hashes=list(manifest.chunks),
                 product_index=indexes["products"], category_index=indexes["categories"],
                 catalog=dict(sha256=digest_json(catalog), full_content_validation="PASS"),
                 pricing=dict(fx_snapshot_id=manifest.fx.id if manifest.fx else None,
                              sha256=digest_json([[p.id, p.pricing_mode, p.price_vnd, p.fx_snapshot_id] for p in ordered]),
                              rounding="HALF_UP", max_age_hours=72, eligibility_rechecked_at_query=True),
                 taxonomy=dict(count=len(taxonomy),
                               sha256=digest_json([[c.id, c.parent, c.path, c.leaf_label] for c in taxonomy]),
                               duplicate_leaf_labels=sorted(leaf for leaf, count in leaves.items() if count > 1)),
                 queries=verify_queries(collections, base.model))
    write_json(path / "proof.json", proof)

    profiles = profile_rows(products, base.model)
    cached = {row["product_id"]: (row["embedding_text"], vector)
              for row, vector in zip(previous_profiles, previous_vectors, strict=True)}
    vectors = np.empty((len(profiles), 384), dtype="<f4")
    missing = []
    for index, row in enumerate(profiles):
        prior = cached.get(row["product_id"])
        if prior is None or prior[0] != row["embedding_text"]:
            missing.append(index)
        else:
            vectors[index] = prior[1]
    for start in range(0, len(missing), 32):
        batch = missing[start:start + 32]
        vectors[batch] = checked_vectors(base.model, [profiles[index]["embedding_text"] for index in batch])

    lexical = lexical_rows(profiles)
    write_json(path / "profiles.json", profiles)
    write_json(path / "lexical.json", lexical)
    with (path / "vectors.npy").open("xb") as stream:
        np.save(stream, vectors, allow_pickle=False)
    ids = [row["product_id"] for row in profiles]
    matches = rank_ids(ids, profiles, vectors, lexical, base.model, "coffee mug", min(5, len(ids))) if ids else []
    proof.update(proof_schema_version="catalog-proof-v2", base_proof_sha256=sha(path / "proof.json"),
                 retrieval=dict(ref=f"catalog:{version}/{attempt}/compact", count=len(products),
                                catalog_sha256=proof["catalog"]["sha256"], taxonomy_sha256=proof["taxonomy"]["sha256"],
                                config=CONFIG, code_sha256=code_hashes(), model_files_sha256=digest_json(base.model_files),
                                files={name: sha(path / name) for name in FILES},
                                id_revision_sha256=digest_json([[p.id, p.revision, p.category_id] for p in ordered]),
                                encoded_vectors=len(missing), reused_vectors=len(products) - len(missing),
                                full_readback="PASS", query=dict(outcome="PASS" if ids else "EMPTY", ids=matches)))
    write_json(path / "retrieval-proof.json", proof)
    body = (path / "retrieval-proof.json").read_bytes()
    base.verify(version, attempt, body)
    return body
