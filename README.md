<h1 align="center">Smart Product Advisor — Conversational AI & Hybrid Retrieval Chatbot</h1>

<p align="center">
  <a href="README.md"><img src="https://img.shields.io/badge/EN-English-0969da?style=for-the-badge" alt="English"></a>
  <a href="README.vi.md"><img src="https://img.shields.io/badge/VN-Ti%E1%BA%BFng%20Vi%E1%BB%87t-6e7781?style=for-the-badge" alt="Tiếng Việt"></a>
</p>

A full-stack e-commerce product discovery platform for the **Home & Kitchen** domain (~15,700 products), combining a **FastAPI conversational AI recommendation service** with a **Spring Boot web storefront**.

> **My Role (AI Engineer):** I designed and built the **AI Recommendation & Conversational Chatbot (`ai-service/`)**, including multi-turn dialogue state tracking, structured LLM need extraction, cross-lingual Vietnamese → English catalog grounding, two-stage hybrid retrieval (SQL + dense embeddings + BM25/RRF), local ONNX BGE reranking, and evidence-grounded LLM verification to prevent product hallucination.

---

## Project Overview

Traditional keyword search struggles when shoppers express needs conversationally in Vietnamese (e.g., *"mình cần thảm trải sàn cho phòng khách 20m2, cỡ 150x220cm, ưu tiên màu xanh, tầm dưới 500k"*) against an English e-commerce catalog.

This system bridges that gap with two decoupled services:
- **`ai-service/` (Core Focus — Python / FastAPI):** Multi-turn RAG & hybrid recommendation chatbot that iteratively clarifies user needs, filters and ranks real catalog items, and generates grounded Vietnamese recommendations.
- **`web-platform/` (Supporting Storefront — Java 17 / Spring Boot):** E-commerce web application with catalog management, MySQL persistence (Flyway migrations), and HTTP integration to the AI service.

---

## AI Chatbot Architecture

```text
User Message (Vietnamese, multi-turn)
 │
 ▼
┌───────────────────────────────────────────────────────────────────────────┐
│ 1. Need Extraction & Constraint Separation (Qwen LLM #1, temperature=0)  │
│    • Strict JSON schema with few-shot prompting (reasoning disabled)     │
│    • Extracts slots: category, price_range, color, material, style,      │
│      brand, size_space, product_size_text, free_text                     │
│    • Separates hard constraints ("bắt buộc màu đỏ") vs. soft preferences │
└─────────────────────────────────┬─────────────────────────────────────────┘
                                  ▼
┌───────────────────────────────────────────────────────────────────────────┐
│ 2. Dialogue State Manager (session_manager.py / aiu04/dialogue.py)        │
│    • Tracks cumulative slots, hard_constraint_slots & shown_product_ids   │
│    • Decides next action: ASK_HARD_SLOT | ASK_SOFT_SLOT |                 │
│      SEARCH_PRODUCTS | END_SESSION                                        │
└─────────────────────────────────┬─────────────────────────────────────────┘
                                  ▼  (when ready to search)
┌───────────────────────────────────────────────────────────────────────────┐
│ 3. Cross-Lingual Grounding (VI → EN Catalog Attributes)                   │
│    • Category Mapper: ChromaDB vector similarity + curated word-boundary  │
│      Vietnamese hints → 1,127 real English leaf_category values           │
│    • Color Mapper: Shared taxonomy → standardized EN JSON color arrays    │
│    • Size & Currency: Dimension parser (±20% tolerance) & VND ↔ USD       │
└─────────────────────────────────┬─────────────────────────────────────────┘
                                  ▼
┌───────────────────────────────────────────────────────────────────────────┐
│ 4. Two-Stage Hybrid Retrieval & Local Reranking                           │
│    • Stage 1 (Hard SQL Filter — MySQL): filters by leaf_category, price,  │
│      product dimensions, and hard-constrained color/brand                 │
│    • Stage 2 (Semantic + Hybrid Ranking):                                 │
│      - Dense embeddings: paraphrase-multilingual-MiniLM-L12-v2 (384-dim)  │
│      - Lexical + Fusion: BM25 (k1=1.2, b=0.75) + RRF (k=60)               │
│      - Injects soft preferences (style, material, free_text, soft color/  │
│        brand) as ranking signals without dropping candidates              │
│    • Stage 3 (Optional Cross-Encoder Reranker):                           │
│      - Local FP32 ONNX BGE reranker (CPU via onnxruntime) with RAM gates  │
│    • Fallback (Controlled Near-Match): relaxes 1 constraint at a time     │
│      (never category) and attaches explicit mismatch reasons              │
└─────────────────────────────────┬─────────────────────────────────────────┘
                                  ▼
┌───────────────────────────────────────────────────────────────────────────┐
│ 5. Evidence-Grounded Verifier & Response Generation (Qwen LLM #2)         │
│    • Strict JSON audit requiring verbatim quotes from catalog fields      │
│      (exact / suitable / uncertain / conflict)                            │
│    • Generates natural Vietnamese response grounded strictly in real SKUs │
└───────────────────────────────────────────────────────────────────────────┘
```

---

## Key AI Engineering Highlights

### 1. Decoupled LLM Pipeline (Extraction vs. Generation)
- Separates **NeedExtractor** (`src/need_extractor.py`) from **ResponseService** (`main.py`, `src/few_shot_examples.py`), enforcing a predictable **2-LLM-call budget per turn**.
- Extraction runs at `temperature=0` with few-shot examples and explicit JSON schema validation; malformed outputs never overwrite valid session state.
- Distinguishes **hard constraints** (e.g., *"bắt buộc màu xanh"* → enforced in SQL) from **soft preferences** (e.g., *"ưu tiên màu xanh"* → passed as semantic ranking signals so products with incomplete metadata aren't unfairly dropped).
- Explicitly separates **room/space size** (`size_space`, e.g., *"phòng khách 20m²"*) from **product dimensions** (`product_size_text`, e.g., *"thảm 150x220cm"*) so room area is never mistakenly applied as a product dimension filter.

### 2. Cross-Lingual Attribute Mapping (Zero Extra LLM Calls)
- **Category Mapping (`src/category_mapper.py`):** Maps Vietnamese product terms to real English `leaf_category` names (1,127 categories) using a dedicated ChromaDB index (`paraphrase-multilingual-MiniLM-L12-v2`) combined with a curated word-boundary Vietnamese hint table (`VI_CATEGORY_HINTS`) to fix short/ambiguous noun failures (e.g., *"nồi"*).
- **Color & Size Normalization (`src/color_mapper.py`, `src/size_normalization.py`):** Uses a shared normalization taxonomy between data ingestion and runtime, querying multi-color products accurately via MySQL `JSON_CONTAINS(colors_json, ...)` and matching parsed 2D product dimensions within a configurable tolerance (`±20%`).

### 3. Hybrid Retrieval & Local ONNX BGE Reranking
- **Two-Stage Retrieval (`src/vector_search.py`, `integration/aiu03/retrieval.py`):** Filters first in MySQL to a compact candidate set, then fetches pre-computed 384-dim normalized embeddings by ID (ChromaDB / compact `.npy` artifacts) and fuses dense cosine similarity with **BM25 + Reciprocal Rank Fusion (RRF, `k=60`)**.
- **Local ONNX Reranker (`integration/aiu06/bge.py`):** Supports CPU-based FP32 ONNX BGE cross-encoder reranking via `onnxruntime`, complete with SHA-256 model graph verification, memory budget checks (`GlobalMemoryStatusEx`), and warmup validation.
- **Anti-Repetition & Transparent Near-Match Fallback:** Tracks `shown_product_ids` per session so follow-up turns surface fresh items. When strict filtering returns 0 results, `find_near_matches()` relaxes one constraint at a time (never `category`) and passes the exact mismatch reason to the LLM so it transparently informs the user.

### 4. Hallucination Control & Verbatim Evidence Auditing
- **Strict Verifier (`integration/aiu04/verifier.py`):** Audits top retrieved candidates against user slots using strict JSON parsing (rejecting duplicate keys, non-finite floats, or out-of-bounds payloads) and verifies that every `evidence` quote appears **verbatim** inside the product's catalog fields before accepting a product as `exact` or `suitable`.
- **Budget & Guardrails (`src/development_budget.py`, `integration/aiu04/guard.py`):** Enforces per-turn deadlines, token/dispatch caps, and graceful degradation when external LLM providers or optional indexes are unavailable.

---

## Evaluation & Benchmarks

Evaluated on the **15,714-SKU Home & Kitchen catalog** across two Vietnamese query suites (**91 fixed queries** and **200 simulated queries**), plus **40 multi-turn simulated conversations** and **173/173 passing automated tests** for the standalone AI service.

### 1. Retrieval & Recommendation Quality (Baseline → Upgraded Pipeline)

Adding hybrid BM25/RRF retrieval, local ONNX BGE cross-encoder reranking, and strict verbatim LLM verification improved top-1 ranking accuracy and sharply reduced irrelevant recommendations:

| Benchmark Set | P@1 | P@3 | P@5 | Returned-Item Relevance |
| --- | --- | --- | --- | --- |
| **91 Fixed VI Queries** | 43.96% → **57.14%** (+13.18 pp) | 33.33% → **36.63%** | 27.25% → **27.91%** | 56.62% (124/219) → **90.07%** (127/141) |
| **200 Simulated VI Queries** | 39.50% → **53.50%** (+14.00 pp) | 19.00% → **24.50%** | 13.00% → **15.20%** | 31.55% (130/412) → **92.68%** (152/164) |

- **Statistical Confidence (P@1 gain, 95% bootstrap CI):** `[+3.30, +23.08]` pp (91 queries) and `[+6.50, +22.00]` pp (200 queries).
- **Mean Relevance Score (0–3 scale, 200 queries):** `1.605` (K=1), `0.732` (K=3), `0.457` (K=5) with empty slots scored as `0`.

### 2. Multi-Turn Dialogue Progression (40 Simulated Conversations)

| Turn Checkpoint | P@1 | P@3 | P@5 |
| --- | --- | --- | --- |
| Turn 1 | 30.00% | 20.00% | 13.50% |
| **Turn 3 (Peak)** | **50.00%** | **24.17%** | **18.00%** |
| Turn 5 | 35.00% | 14.17% | 10.00% |

*Key takeaway:* Recommendation quality peaks at **Turn 3** after clarifying core constraints and drops by Turn 5 due to over-constraining, directly motivating our bounded clarification policy (`MAX_SOFT_SLOT_QUESTIONS = 2`).

### 3. Quality vs. Latency Trade-off (CPU Local Reranker + Verifier)

| Benchmark Set | Median Latency | P95 Latency |
| --- | --- | --- |
| **91 Fixed VI Queries** | 4.06s → 20.93s | 11.41s → 33.90s |
| **200 Simulated VI Queries** | 3.03s → 21.00s | 5.24s → 33.18s |

*Notes on methodology:* Relevance labels (0–3 scale; scores 2–3 counted as relevant with zero hard-constraint violations; fixed-`K` denominator) were generated by an LLM-as-a-judge rather than human annotators. Both query sets were used for iterative tuning and regression testing rather than a blind hold-out split, and latency was measured end-to-end on local CPU (ONNX FP32 BGE + external Qwen API).

---

## Tech Stack

| Layer | Technologies |
| --- | --- |
| **AI / NLP & Retrieval** | Python, `sentence-transformers` (`paraphrase-multilingual-MiniLM-L12-v2`), ChromaDB, NumPy, BM25 + RRF, ONNX Runtime (FP32 BGE Reranker) |
| **LLM Integration** | Qwen (via OpenAI-compatible SDK — OpenRouter / Alibaba Cloud), Few-shot JSON Extraction, Evidence Verifier |
| **AI Backend & Data** | FastAPI, Uvicorn, Pydantic, SQLAlchemy, PyMySQL, Pandas, MySQL 8 |
| **Testing** | Python `unittest` (catalog matching, constraint normalization, verifier guardrails, ONNX/BGE & dialogue parity tests) |
| **Web Storefront** | Java 17, Spring Boot 4.1.1, Maven Wrapper, Flyway, MySQL 8 |

---

## Repository Structure

```text
.
├── ai-service/                         # Core AI Chatbot & Recommendation Service (My Focus)
│   ├── System_ChatBox/
│   │   ├── main.py                     # FastAPI entrypoint (/chat, /health) & 2-stage pipeline
│   │   ├── src/
│   │   │   ├── need_extractor.py       # LLM #1: structured slot & hard-constraint extraction
│   │   │   ├── session_manager.py      # Multi-turn dialogue state & action policy
│   │   │   ├── vector_search.py        # Stage 2: ChromaDB dense semantic ranking
│   │   │   ├── category_mapper.py      # VI → EN leaf_category mapper (vector + hints)
│   │   │   ├── color_mapper.py         # VI → EN color mapper & shared taxonomy
│   │   │   ├── size_normalization.py   # Free-text product dimension parser
│   │   │   ├── currency.py             # VND ↔ USD conversion utilities
│   │   │   ├── few_shot_examples.py    # Conversational style & grounding prompts
│   │   │   └── catalog_*.py            # Versioned catalog sync, validation & runtime binding
│   │   ├── scripts/                    # Offline pipelines (MySQL import, ChromaDB index builders)
│   │   ├── tools/                      # Dev diagnostics (Chroma inspector, Qwen & mapper tests)
│   │   ├── tests/                      # Unit tests for matching, sync, budget & chat flow
│   │   └── requirements.txt
│   └── integration/                    # Hardened retrieval & verification engine
│       ├── aiu03/                      # Compact MiniLM + BM25/RRF hybrid retrieval & query layer
│       ├── aiu04/                      # Generation-bound dialogue engine & verbatim LLM verifier
│       ├── aiu06/                      # Local FP32 ONNX BGE cross-encoder reranker & workers
│       ├── aiu07/                      # Runtime guards, session policy & lifecycle management
│       └── tests/                      # Integration & parity test suites
│
├── web-platform/                       # Java 17 / Spring Boot web storefront & Flyway migrations
└── LICENSE                             # MIT License
```

---

## Getting Started (AI Service)

> **Note:** Raw catalog CSV datasets, generated ChromaDB indexes, ONNX model weights, and API keys are excluded from Git.

### 1. Setup Environment

```bash
cd ai-service/System_ChatBox
python -m venv .venv

# Windows
.venv\Scripts\activate
# macOS / Linux
source .venv/bin/activate

pip install -r requirements.txt
cp .env.example .env
```

Configure `.env` with your local MySQL credentials, catalog CSV path, and Qwen API key (OpenRouter or Alibaba Cloud):

```dotenv
DB_HOST=localhost
DB_PORT=3306
DB_USER=root
DB_PASSWORD=your_password
DB_NAME=klcn_chatbot

QWEN_API_KEY=your_api_key
QWEN_BASE_URL=https://openrouter.ai/api/v1
QWEN_MODEL=qwen/qwen-turbo

CATALOG_CSV_PATH=/path/to/catalog.csv
```

### 2. Build Local Data & Vector Indexes (One-Time Offline Step)

Run from `ai-service/System_ChatBox/`:

```bash
python scripts/import_to_mysql.py
python scripts/build_vector_index.py
python scripts/build_category_index.py
```

### 3. Run Unit Tests & Start the API

```bash
# Run unit tests
python -m unittest discover -s tests -p "test_*.py"

# Start FastAPI server
uvicorn main:app --host 127.0.0.1 --port 8000 --workers 1
```

Interactive Swagger UI is available at `http://127.0.0.1:8000/docs`.

### Running the Web Storefront (Optional)

```powershell
cd web-platform
.\mvnw.cmd test
# Configure MySQL env vars from web-platform/.env.example, then:
.\mvnw.cmd spring-boot:run
```

---

## License

MIT License — see [LICENSE](LICENSE) for details.
