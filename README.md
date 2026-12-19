# Smart Product Advisor — Conversational AI & Hybrid Retrieval Chatbot

[English](#english) | [Tiếng Việt](#tiếng-việt)

---

## English

A full-stack e-commerce product discovery platform for the **Home & Kitchen** domain (~15,700 products), combining a **FastAPI conversational AI recommendation service** with a **Spring Boot web storefront**.

> **My Role (AI Engineer):** I designed and built the **AI Recommendation & Conversational Chatbot (`ai-service/`)**, including multi-turn dialogue state tracking, structured LLM need extraction, cross-lingual Vietnamese → English catalog grounding, two-stage hybrid retrieval (SQL + dense embeddings + BM25/RRF), local ONNX BGE reranking, and evidence-grounded LLM verification to prevent product hallucination.

### Project Overview

Traditional keyword search struggles when shoppers express needs conversationally in Vietnamese (e.g., *"mình cần thảm trải sàn cho phòng khách 20m2, cỡ 150x220cm, ưu tiên màu xanh, tầm dưới 500k"*) against an English e-commerce catalog.

This system bridges that gap with two decoupled services:
- **`ai-service/` (Core Focus — Python / FastAPI):** Multi-turn RAG & hybrid recommendation chatbot that iteratively clarifies user needs, filters and ranks real catalog items, and generates grounded Vietnamese recommendations.
- **`web-platform/` (Supporting Storefront — Java 17 / Spring Boot):** E-commerce web application with catalog management, MySQL persistence (Flyway migrations), and HTTP integration to the AI service.

### AI Chatbot Architecture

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

### Key AI Engineering Highlights

#### 1. Decoupled LLM Pipeline (Extraction vs. Generation)
- Separates **NeedExtractor** (`src/need_extractor.py`) from **ResponseService** (`main.py`, `src/few_shot_examples.py`), enforcing a predictable **2-LLM-call budget per turn**.
- Extraction runs at `temperature=0` with few-shot examples and explicit JSON schema validation; malformed outputs never overwrite valid session state.
- Distinguishes **hard constraints** (e.g., *"bắt buộc màu xanh"* → enforced in SQL) from **soft preferences** (e.g., *"ưu tiên màu xanh"* → passed as semantic ranking signals so products with incomplete metadata aren't unfairly dropped).
- Explicitly separates **room/space size** (`size_space`, e.g., *"phòng khách 20m²"*) from **product dimensions** (`product_size_text`, e.g., *"thảm 150x220cm"*) so room area is never mistakenly applied as a product dimension filter.

#### 2. Cross-Lingual Attribute Mapping (Zero Extra LLM Calls)
- **Category Mapping (`src/category_mapper.py`):** Maps Vietnamese product terms to real English `leaf_category` names (1,127 categories) using a dedicated ChromaDB index (`paraphrase-multilingual-MiniLM-L12-v2`) combined with a curated word-boundary Vietnamese hint table (`VI_CATEGORY_HINTS`) to fix short/ambiguous noun failures (e.g., *"nồi"*).
- **Color & Size Normalization (`src/color_mapper.py`, `src/size_normalization.py`):** Uses a shared normalization taxonomy between data ingestion and runtime, querying multi-color products accurately via MySQL `JSON_CONTAINS(colors_json, ...)` and matching parsed 2D product dimensions within a configurable tolerance (`±20%`).

#### 3. Hybrid Retrieval & Local ONNX BGE Reranking
- **Two-Stage Retrieval (`src/vector_search.py`, `integration/aiu03/retrieval.py`):** Filters first in MySQL to a compact candidate set, then fetches pre-computed 384-dim normalized embeddings by ID (ChromaDB / compact `.npy` artifacts) and fuses dense cosine similarity with **BM25 + Reciprocal Rank Fusion (RRF, `k=60`)**.
- **Local ONNX Reranker (`integration/aiu06/bge.py`):** Supports CPU-based FP32 ONNX BGE cross-encoder reranking via `onnxruntime`, complete with SHA-256 model graph verification, memory budget checks (`GlobalMemoryStatusEx`), and warmup validation.
- **Anti-Repetition & Transparent Near-Match Fallback:** Tracks `shown_product_ids` per session so follow-up turns surface fresh items. When strict filtering returns 0 results, `find_near_matches()` relaxes one constraint at a time (never `category`) and passes the exact mismatch reason to the LLM so it transparently informs the user.

#### 4. Hallucination Control & Verbatim Evidence Auditing
- **Strict Verifier (`integration/aiu04/verifier.py`):** Audits top retrieved candidates against user slots using strict JSON parsing (rejecting duplicate keys, non-finite floats, or out-of-bounds payloads) and verifies that every `evidence` quote appears **verbatim** inside the product's catalog fields before accepting a product as `exact` or `suitable`.
- **Budget & Guardrails (`src/development_budget.py`, `integration/aiu04/guard.py`):** Enforces per-turn deadlines, token/dispatch caps, and graceful degradation when external LLM providers or optional indexes are unavailable.

### Evaluation & Benchmarks

Evaluated on the **15,714-SKU Home & Kitchen catalog** across two Vietnamese query suites (**91 fixed queries** and **200 simulated queries**), plus **40 multi-turn simulated conversations** and **173/173 passing automated tests** for the standalone AI service.

#### 1. Retrieval & Recommendation Quality (Baseline → Upgraded Pipeline)

Adding hybrid BM25/RRF retrieval, local ONNX BGE cross-encoder reranking, and strict verbatim LLM verification improved top-1 ranking accuracy and sharply reduced irrelevant recommendations:

| Benchmark Set | P@1 | P@3 | P@5 | Returned-Item Relevance |
| --- | --- | --- | --- | --- |
| **91 Fixed VI Queries** | 43.96% → **57.14%** (+13.18 pp) | 33.33% → **36.63%** | 27.25% → **27.91%** | 56.62% (124/219) → **90.07%** (127/141) |
| **200 Simulated VI Queries** | 39.50% → **53.50%** (+14.00 pp) | 19.00% → **24.50%** | 13.00% → **15.20%** | 31.55% (130/412) → **92.68%** (152/164) |

- **Statistical Confidence (P@1 gain, 95% bootstrap CI):** `[+3.30, +23.08]` pp (91 queries) and `[+6.50, +22.00]` pp (200 queries).
- **Mean Relevance Score (0–3 scale, 200 queries):** `1.605` (K=1), `0.732` (K=3), `0.457` (K=5) with empty slots scored as `0`.

#### 2. Multi-Turn Dialogue Progression (40 Simulated Conversations)

| Turn Checkpoint | P@1 | P@3 | P@5 |
| --- | --- | --- | --- |
| Turn 1 | 30.00% | 20.00% | 13.50% |
| **Turn 3 (Peak)** | **50.00%** | **24.17%** | **18.00%** |
| Turn 5 | 35.00% | 14.17% | 10.00% |

*Key takeaway:* Recommendation quality peaks at **Turn 3** after clarifying core constraints and drops by Turn 5 due to over-constraining, directly motivating our bounded clarification policy (`MAX_SOFT_SLOT_QUESTIONS = 2`).

#### 3. Quality vs. Latency Trade-off (CPU Local Reranker + Verifier)

| Benchmark Set | Median Latency | P95 Latency |
| --- | --- | --- |
| **91 Fixed VI Queries** | 4.06s → 20.93s | 11.41s → 33.90s |
| **200 Simulated VI Queries** | 3.03s → 21.00s | 5.24s → 33.18s |

*Notes on methodology:* Relevance labels (0–3 scale; scores 2–3 counted as relevant with zero hard-constraint violations; fixed-`K` denominator) were generated by an LLM-as-a-judge rather than human annotators. Both query sets were used for iterative tuning and regression testing rather than a blind hold-out split, and latency was measured end-to-end on local CPU (ONNX FP32 BGE + external Qwen API).

### Tech Stack

| Layer | Technologies |
| --- | --- |
| **AI / NLP & Retrieval** | Python, `sentence-transformers` (`paraphrase-multilingual-MiniLM-L12-v2`), ChromaDB, NumPy, BM25 + RRF, ONNX Runtime (FP32 BGE Reranker) |
| **LLM Integration** | Qwen (via OpenAI-compatible SDK — OpenRouter / Alibaba Cloud), Few-shot JSON Extraction, Evidence Verifier |
| **AI Backend & Data** | FastAPI, Uvicorn, Pydantic, SQLAlchemy, PyMySQL, Pandas, MySQL 8 |
| **Testing** | Python `unittest` (catalog matching, constraint normalization, verifier guardrails, ONNX/BGE & dialogue parity tests) |
| **Web Storefront** | Java 17, Spring Boot 4.1.1, Maven Wrapper, Flyway, MySQL 8 |

### Repository Structure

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

### Getting Started (AI Service)

> **Note:** Raw catalog CSV datasets, generated ChromaDB indexes, ONNX model weights, and API keys are excluded from Git.

#### 1. Setup Environment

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

#### 2. Build Local Data & Vector Indexes (One-Time Offline Step)

Run from `ai-service/System_ChatBox/`:

```bash
python scripts/import_to_mysql.py
python scripts/build_vector_index.py
python scripts/build_category_index.py
```

#### 3. Run Unit Tests & Start the API

```bash
# Run unit tests
python -m unittest discover -s tests -p "test_*.py"

# Start FastAPI server
uvicorn main:app --host 127.0.0.1 --port 8000 --workers 1
```

Interactive Swagger UI is available at `http://127.0.0.1:8000/docs`.

#### Running the Web Storefront (Optional)

```powershell
cd web-platform
.\mvnw.cmd test
# Configure MySQL env vars from web-platform/.env.example, then:
.\mvnw.cmd spring-boot:run
```

---

## Tiếng Việt

Nền tảng tìm kiếm và tư vấn sản phẩm thương mại điện tử cho lĩnh vực **Home & Kitchen** (~15.700 sản phẩm), kết hợp **dịch vụ AI Chatbot tư vấn (Python / FastAPI)** với **website bán hàng (Java / Spring Boot)**.

> **Vai trò chính của tôi (AI Engineer):** Phụ trách thiết kế và xây dựng toàn bộ **dịch vụ AI Chatbot & hệ thống gợi ý (`ai-service/`)**, bao gồm: quản lý trạng thái hội thoại nhiều lượt, trích xuất nhu cầu có cấu trúc bằng LLM, ánh xạ thuộc tính xuyên ngôn ngữ Việt → Anh, truy xuất kết hợp 2 tầng (SQL + dense embeddings + BM25/RRF), reranker BGE ONNX chạy local trên CPU và kiểm duyệt trích dẫn nguyên văn để chống hallucination.

### Tổng quan dự án

Tìm kiếm theo từ khóa truyền thống hoạt động kém hiệu quả khi người dùng diễn đạt nhu cầu tự nhiên bằng tiếng Việt (ví dụ: *"mình cần thảm trải sàn cho phòng khách 20m2, cỡ 150x220cm, ưu tiên màu xanh, tầm dưới 500k"*) trên một catalog sản phẩm gốc tiếng Anh.

Hệ thống được tách thành hai dịch vụ độc lập:
- **`ai-service/` (Trọng tâm — Python / FastAPI):** Chatbot tư vấn hội thoại nhiều lượt sử dụng RAG & truy xuất lai (hybrid retrieval), chủ động hỏi làm rõ nhu cầu, lọc/xếp hạng trên catalog thật và sinh phản hồi tự nhiên bằng tiếng Việt.
- **`web-platform/` (Website hỗ trợ — Java 17 / Spring Boot):** Ứng dụng web bán hàng với quản lý catalog, lưu trữ MySQL (Flyway migration) và tích hợp gọi API sang `ai-service/`.

### Kiến trúc AI Chatbot

```text
Tin nhắn người dùng (Tiếng Việt, nhiều lượt)
 │
 ▼
┌───────────────────────────────────────────────────────────────────────────┐
│ 1. Trích xuất nhu cầu & tách ràng buộc (Qwen LLM #1, temperature=0)      │
│    • Ép JSON schema chặt với few-shot prompting (tắt reasoning/thinking) │
│    • Trích các slot: category, price_range, color, material, style,      │
│      brand, size_space, product_size_text, free_text                     │
│    • Phân biệt ràng buộc cứng ("bắt buộc màu đỏ") vs. ưu tiên mềm        │
└─────────────────────────────────┬─────────────────────────────────────────┘
                                  ▼
┌───────────────────────────────────────────────────────────────────────────┐
│ 2. Quản lý hội thoại (session_manager.py / aiu04/dialogue.py)            │
│    • Lưu tích lũy slots, hard_constraint_slots & shown_product_ids       │
│    • Quyết định hành động: ASK_HARD_SLOT | ASK_SOFT_SLOT |               │
│      SEARCH_PRODUCTS | END_SESSION                                        │
└─────────────────────────────────┬─────────────────────────────────────────┘
                                  ▼  (khi đủ thông tin tìm kiếm)
┌───────────────────────────────────────────────────────────────────────────┐
│ 3. Ánh xạ xuyên ngôn ngữ (Thuộc tính Tiếng Việt → Catalog Tiếng Anh)     │
│    • Category Mapper: ChromaDB vector similarity + bảng gợi ý từ khóa    │
│      theo ranh giới từ → 1.127 leaf_category tiếng Anh thật              │
│    • Color Mapper: Taxonomy dùng chung → mảng JSON màu chuẩn tiếng Anh   │
│    • Size & Currency: Parse kích thước (±20% dung sai) & quy đổi VND/USD │
└─────────────────────────────────┬─────────────────────────────────────────┘
                                  ▼
┌───────────────────────────────────────────────────────────────────────────┐
│ 4. Truy xuất lai 2 tầng & Reranking chạy local                           │
│    • Tầng 1 (Lọc cứng SQL — MySQL): lọc theo leaf_category, giá, kích    │
│      thước sản phẩm, và color/brand nếu user yêu cầu bắt buộc            │
│    • Tầng 2 (Xếp hạng ngữ nghĩa + Hybrid):                               │
│      - Dense embeddings: paraphrase-multilingual-MiniLM-L12-v2 (384-dim) │
│      - Lexical + Fusion: BM25 (k1=1.2, b=0.75) + RRF (k=60)              │
│      - Đưa ưu tiên mềm (style, material, free_text, color/brand mềm) vào │
│        tín hiệu xếp hạng mà không loại oan sản phẩm thiếu metadata       │
│    • Tầng 3 (Cross-Encoder Reranker tùy chọn):                           │
│      - BGE FP32 ONNX chạy local trên CPU (onnxruntime) có kiểm soát RAM  │
│    • Fallback (Gợi ý gần nhất có kiểm soát): nới từng tiêu chí một       │
│      (không bao giờ nới category) và ghi rõ sản phẩm lệch ở đâu          │
└─────────────────────────────────┬─────────────────────────────────────────┘
                                  ▼
┌───────────────────────────────────────────────────────────────────────────┐
│ 5. Kiểm duyệt bằng chứng & sinh phản hồi (Qwen LLM #2)                   │
│    • Verifier ép JSON chặt, yêu cầu trích dẫn nguyên văn từ catalog      │
│      (exact / suitable / uncertain / conflict)                            │
│    • Sinh câu trả lời tiếng Việt tự nhiên, bám sát 100% sản phẩm thật    │
└───────────────────────────────────────────────────────────────────────────┘
```

### Điểm nổi bật kỹ thuật AI

#### 1. Tách biệt hoàn toàn Extraction và Generation (2 lần gọi LLM/lượt)
- Tách riêng **NeedExtractor** (`src/need_extractor.py`) và **ResponseService** (`main.py`, `src/few_shot_examples.py`), đảm bảo ngân sách cố định **2 lần gọi LLM mỗi lượt chat**.
- Bước trích xuất chạy ở `temperature=0` kèm few-shot và kiểm tra schema JSON chặt; output lỗi không bao giờ ghi đè trạng thái phiên hợp lệ.
- Phân biệt rõ **ràng buộc cứng** (*"bắt buộc màu xanh"* → lọc SQL) và **ưu tiên mềm** (*"ưu tiên màu xanh"* → đưa vào tín hiệu xếp hạng ngữ nghĩa để không loại bỏ sản phẩm thiếu dữ liệu màu).
- Tách riêng **kích thước không gian/phòng** (`size_space`, ví dụ *"phòng khách 20m²"*) với **kích thước bản thân sản phẩm** (`product_size_text`, ví dụ *"thảm 150x220cm"*) để tránh lọc nhầm diện tích phòng vào kích thước sản phẩm.

#### 2. Ánh xạ thuộc tính xuyên ngôn ngữ (không tốn thêm LLM call)
- **Category Mapping (`src/category_mapper.py`):** Dịch loại sản phẩm tiếng Việt sang 1.127 `leaf_category` tiếng Anh thật bằng chỉ mục ChromaDB riêng (`paraphrase-multilingual-MiniLM-L12-v2`) kết hợp bảng gợi ý từ khóa khớp nguyên từ (`VI_CATEGORY_HINTS`) để xử lý các danh từ ngắn/mơ hồ (như *"nồi"*).
- **Chuẩn hóa màu sắc & kích thước (`src/color_mapper.py`, `src/size_normalization.py`):** Dùng chung bộ taxonomy màu giữa bước làm sạch dữ liệu và runtime, truy vấn sản phẩm nhiều màu chính xác qua `JSON_CONTAINS(colors_json, ...)` trên MySQL và đối chiếu kích thước 2 chiều trong dung sai cấu hình được (`±20%`).

#### 3. Truy xuất lai (Hybrid Retrieval) & BGE Reranker chạy ONNX local
- **Truy xuất 2 tầng (`src/vector_search.py`, `integration/aiu03/retrieval.py`):** Lọc cứng ở MySQL trước để thu gọn tập ứng viên, sau đó lấy vector 384 chiều đã chuẩn hóa theo ID (ChromaDB / artifact `.npy`) và kết hợp cosine similarity với **BM25 + Reciprocal Rank Fusion (RRF, `k=60`)**.
- **Local ONNX Reranker (`integration/aiu06/bge.py`):** Hỗ trợ cross-encoder BGE FP32 chạy trên CPU bằng `onnxruntime`, tích hợp kiểm tra mã băm SHA-256 của graph, kiểm tra ngưỡng RAM trống (`GlobalMemoryStatusEx`) và bước warmup trước khi nhận request.
- **Chống lặp & gợi ý gần nhất minh bạch:** Lưu `shown_product_ids` theo phiên để các lượt hỏi tiếp luôn ra mẫu mới. Khi lọc chặt ra 0 sản phẩm, `find_near_matches()` nới lần lượt từng tiêu chí (không bao giờ nới `category`) và truyền lý do lệch cụ thể cho LLM để báo thật với người dùng.

#### 4. Kiểm soát Hallucination & kiểm duyệt trích dẫn nguyên văn
- **Strict Verifier (`integration/aiu04/verifier.py`):** Kiểm duyệt các ứng viên top đầu bằng parser JSON chặt (từ chối trùng key, giá trị non-finite, vượt giới hạn payload) và xác minh mọi đoạn `evidence` phải xuất hiện **nguyên văn** trong dữ liệu catalog trước khi chấp nhận ở mức `exact` hoặc `suitable`.
- **Budget & Guardrails (`src/development_budget.py`, `integration/aiu04/guard.py`):** Giới hạn deadline từng lượt, kiểm soát chi phí/số lần gọi provider và fallback an toàn khi dịch vụ ngoài hoặc index chưa sẵn sàng.

### Đánh giá & Benchmark

Đo trên **catalog 15.714 sản phẩm Home & Kitchen** với hai tập câu hỏi tiếng Việt (**91 câu cố định** và **200 nhu cầu mô phỏng**), **40 hội thoại mô phỏng nhiều lượt**, cùng **173/173 bài test tự động pass** cho dịch vụ AI độc lập.

#### 1. Chất lượng Retrieval & gợi ý (Baseline → Pipeline sau nâng cấp)

Việc kết hợp truy xuất lai BM25/RRF, BGE ONNX cross-encoder reranker và LLM Verifier kiểm duyệt trích dẫn nguyên văn giúp cải thiện rõ rệt độ chính xác ở vị trí đầu tiên (`P@1`) và giảm mạnh sản phẩm không phù hợp:

| Tập đánh giá | P@1 | P@3 | P@5 | Tỷ lệ phù hợp trên SP trả về |
| --- | --- | --- | --- | --- |
| **91 câu tiếng Việt cố định** | 43.96% → **57.14%** (+13.18 pp) | 33.33% → **36.63%** | 27.25% → **27.91%** | 56.62% (124/219) → **90.07%** (127/141) |
| **200 nhu cầu mô phỏng** | 39.50% → **53.50%** (+14.00 pp) | 19.00% → **24.50%** | 13.00% → **15.20%** | 31.55% (130/412) → **92.68%** (152/164) |

- **Khoảng tin cậy 95% bootstrap CI của mức tăng P@1:** `[+3.30, +23.08]` điểm % (tập 91) và `[+6.50, +22.00]` điểm % (tập 200).
- **Điểm phù hợp trung bình (thang 0–3, tập 200 nhu cầu):** `1.605` (K=1), `0.732` (K=3), `0.457` (K=5) — vị trí trống tính 0 điểm.

#### 2. Diễn tiến theo số lượt hội thoại (40 hội thoại mô phỏng)

| Mốc lượt hội thoại | P@1 | P@3 | P@5 |
| --- | --- | --- | --- |
| Lượt 1 | 30.00% | 20.00% | 13.50% |
| **Lượt 3 (Đỉnh)** | **50.00%** | **24.17%** | **18.00%** |
| Lượt 5 | 35.00% | 14.17% | 10.00% |

*Nhận xét kỹ thuật:* Chất lượng gợi ý đạt đỉnh ở **Lượt 3** sau khi làm rõ các tiêu chí chính và giảm ở Lượt 5 do ràng buộc quá chặt/lệch ngữ cảnh — đây là cơ sở trực tiếp cho chính sách giới hạn số lượt hỏi làm rõ (`MAX_SOFT_SLOT_QUESTIONS = 2`).

#### 3. Đánh đổi Chất lượng vs. Độ trễ (CPU ONNX Reranker + Verifier)

| Tập đánh giá | Độ trễ trung vị (Median) | Độ trễ P95 |
| --- | --- | --- |
| **91 câu tiếng Việt cố định** | 4.06s → 20.93s | 11.41s → 33.90s |
| **200 nhu cầu mô phỏng** | 3.03s → 21.00s | 5.24s → 33.18s |

*Ghi chú phương pháp đo:* Nhãn mức độ phù hợp (thang 0–3; mức 2–3 tính là phù hợp nếu không vi phạm ràng buộc cứng; mẫu số K cố định) được chấm tự động theo cơ chế LLM-as-a-judge (chưa qua người chấm độc lập). Cả hai tập câu hỏi đều tham gia quá trình tinh chỉnh/hồi quy nên phản ánh kết quả so sánh nội bộ giữa các cấu hình; độ trễ được đo end-to-end trên CPU cục bộ (ONNX FP32 BGE + Qwen API).

### Công nghệ sử dụng

| Tầng | Công nghệ |
| --- | --- |
| **AI / NLP & Retrieval** | Python, `sentence-transformers` (`paraphrase-multilingual-MiniLM-L12-v2`), ChromaDB, NumPy, BM25 + RRF, ONNX Runtime (FP32 BGE Reranker) |
| **Tích hợp LLM** | Qwen (qua OpenAI-compatible SDK — OpenRouter / Alibaba Cloud), Few-shot JSON Extraction, Evidence Verifier |
| **Backend AI & Dữ liệu** | FastAPI, Uvicorn, Pydantic, SQLAlchemy, PyMySQL, Pandas, MySQL 8 |
| **Kiểm thử** | Python `unittest` (catalog matching, chuẩn hóa ràng buộc, verifier guardrails, ONNX/BGE & dialogue parity) |
| **Website hỗ trợ** | Java 17, Spring Boot 4.1.1, Maven Wrapper, Flyway, MySQL 8 |

### Chạy nhanh dịch vụ AI (Quick Start)

> **Lưu ý:** File catalog CSV, ChromaDB index tự sinh, model weights ONNX và API key không đưa lên Git.

```bash
# 1. Tạo môi trường ảo và cài thư viện
cd ai-service/System_ChatBox
python -m venv .venv
.venv\Scripts\activate          # Windows (macOS/Linux: source .venv/bin/activate)
pip install -r requirements.txt
cp .env.example .env            # Điền cấu hình MySQL, CATALOG_CSV_PATH và QWEN_API_KEY

# 2. Khởi tạo dữ liệu và build vector index (chạy 1 lần từ thư mục System_ChatBox/)
python scripts/import_to_mysql.py
python scripts/build_vector_index.py
python scripts/build_category_index.py

# 3. Chạy unit test và khởi động FastAPI
python -m unittest discover -s tests -p "test_*.py"
uvicorn main:app --host 127.0.0.1 --port 8000 --workers 1
```

Mở `http://127.0.0.1:8000/docs` để test trực tiếp qua Swagger UI.

---

## License

MIT License — see [LICENSE](LICENSE) for details.
