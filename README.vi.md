<h1 align="center">Smart Product Advisor — AI Chatbot Tư Vấn Sản Phẩm & Truy Xuất Lai</h1>

<p align="center">
  <a href="README.md"><img src="https://img.shields.io/badge/EN-English-6e7781?style=for-the-badge" alt="English"></a>
  <a href="README.vi.md"><img src="https://img.shields.io/badge/VN-Ti%E1%BA%BFng%20Vi%E1%BB%87t-0969da?style=for-the-badge" alt="Tiếng Việt"></a>
</p>

Nền tảng tìm kiếm và tư vấn sản phẩm thương mại điện tử cho lĩnh vực **Home & Kitchen** (~15.700 sản phẩm), kết hợp **dịch vụ AI Chatbot tư vấn (Python / FastAPI)** với **website bán hàng (Java / Spring Boot)**.

> **Vai trò chính của tôi (AI Engineer):** Phụ trách thiết kế và xây dựng toàn bộ **dịch vụ AI Chatbot & hệ thống gợi ý (`ai-service/`)**, bao gồm: quản lý trạng thái hội thoại nhiều lượt, trích xuất nhu cầu có cấu trúc bằng LLM, ánh xạ thuộc tính xuyên ngôn ngữ Việt → Anh, truy xuất kết hợp 2 tầng (SQL + dense embeddings + BM25/RRF), reranker BGE ONNX chạy local trên CPU và kiểm duyệt trích dẫn nguyên văn để chống hallucination.

---

## Tổng quan dự án

Tìm kiếm theo từ khóa truyền thống hoạt động kém hiệu quả khi người dùng diễn đạt nhu cầu tự nhiên bằng tiếng Việt (ví dụ: *"mình cần thảm trải sàn cho phòng khách 20m2, cỡ 150x220cm, ưu tiên màu xanh, tầm dưới 500k"*) trên một catalog sản phẩm gốc tiếng Anh.

Hệ thống được tách thành hai dịch vụ độc lập:
- **`ai-service/` (Trọng tâm — Python / FastAPI):** Chatbot tư vấn hội thoại nhiều lượt sử dụng RAG & truy xuất lai (hybrid retrieval), chủ động hỏi làm rõ nhu cầu, lọc/xếp hạng trên catalog thật và sinh phản hồi tự nhiên bằng tiếng Việt.
- **`web-platform/` (Website hỗ trợ — Java 17 / Spring Boot):** Ứng dụng web bán hàng với quản lý catalog, lưu trữ MySQL (Flyway migration) và tích hợp gọi API sang `ai-service/`.

---

## Kiến trúc AI Chatbot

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

---

## Điểm nổi bật kỹ thuật AI

### 1. Tách biệt hoàn toàn Extraction và Generation (2 lần gọi LLM/lượt)
- Tách riêng **NeedExtractor** (`src/need_extractor.py`) và **ResponseService** (`main.py`, `src/few_shot_examples.py`), đảm bảo ngân sách cố định **2 lần gọi LLM mỗi lượt chat**.
- Bước trích xuất chạy ở `temperature=0` kèm few-shot và kiểm tra schema JSON chặt; output lỗi không bao giờ ghi đè trạng thái phiên hợp lệ.
- Phân biệt rõ **ràng buộc cứng** (*"bắt buộc màu xanh"* → lọc SQL) và **ưu tiên mềm** (*"ưu tiên màu xanh"* → đưa vào tín hiệu xếp hạng ngữ nghĩa để không loại bỏ sản phẩm thiếu dữ liệu màu).
- Tách riêng **kích thước không gian/phòng** (`size_space`, ví dụ *"phòng khách 20m²"*) với **kích thước bản thân sản phẩm** (`product_size_text`, ví dụ *"thảm 150x220cm"*) để tránh lọc nhầm diện tích phòng vào kích thước sản phẩm.

### 2. Ánh xạ thuộc tính xuyên ngôn ngữ (không tốn thêm LLM call)
- **Category Mapping (`src/category_mapper.py`):** Dịch loại sản phẩm tiếng Việt sang 1.127 `leaf_category` tiếng Anh thật bằng chỉ mục ChromaDB riêng (`paraphrase-multilingual-MiniLM-L12-v2`) kết hợp bảng gợi ý từ khóa khớp nguyên từ (`VI_CATEGORY_HINTS`) để xử lý các danh từ ngắn/mơ hồ (như *"nồi"*).
- **Chuẩn hóa màu sắc & kích thước (`src/color_mapper.py`, `src/size_normalization.py`):** Dùng chung bộ taxonomy màu giữa bước làm sạch dữ liệu và runtime, truy vấn sản phẩm nhiều màu chính xác qua `JSON_CONTAINS(colors_json, ...)` trên MySQL và đối chiếu kích thước 2 chiều trong dung sai cấu hình được (`±20%`).

### 3. Truy xuất lai (Hybrid Retrieval) & BGE Reranker chạy ONNX local
- **Truy xuất 2 tầng (`src/vector_search.py`, `integration/aiu03/retrieval.py`):** Lọc cứng ở MySQL trước để thu gọn tập ứng viên, sau đó lấy vector 384 chiều đã chuẩn hóa theo ID (ChromaDB / artifact `.npy`) và kết hợp cosine similarity với **BM25 + Reciprocal Rank Fusion (RRF, `k=60`)**.
- **Local ONNX Reranker (`integration/aiu06/bge.py`):** Hỗ trợ cross-encoder BGE FP32 chạy trên CPU bằng `onnxruntime`, tích hợp kiểm tra mã băm SHA-256 của graph, kiểm tra ngưỡng RAM trống (`GlobalMemoryStatusEx`) và bước warmup trước khi nhận request.
- **Chống lặp & gợi ý gần nhất minh bạch:** Lưu `shown_product_ids` theo phiên để các lượt hỏi tiếp luôn ra mẫu mới. Khi lọc chặt ra 0 sản phẩm, `find_near_matches()` nới lần lượt từng tiêu chí (không bao giờ nới `category`) và truyền lý do lệch cụ thể cho LLM để báo thật với người dùng.

### 4. Kiểm soát Hallucination & kiểm duyệt trích dẫn nguyên văn
- **Strict Verifier (`integration/aiu04/verifier.py`):** Kiểm duyệt các ứng viên top đầu bằng parser JSON chặt (từ chối trùng key, giá trị non-finite, vượt giới hạn payload) và xác minh mọi đoạn `evidence` phải xuất hiện **nguyên văn** trong dữ liệu catalog trước khi chấp nhận ở mức `exact` hoặc `suitable`.
- **Budget & Guardrails (`src/development_budget.py`, `integration/aiu04/guard.py`):** Giới hạn deadline từng lượt, kiểm soát chi phí/số lần gọi provider và fallback an toàn khi dịch vụ ngoài hoặc index chưa sẵn sàng.

---

## Đánh giá & Benchmark

Đo trên **catalog 15.714 sản phẩm Home & Kitchen** với hai tập câu hỏi tiếng Việt (**91 câu cố định** và **200 nhu cầu mô phỏng**), **40 hội thoại mô phỏng nhiều lượt**, cùng **173/173 bài test tự động pass** cho dịch vụ AI độc lập.

### 1. Chất lượng Retrieval & gợi ý (Baseline → Pipeline sau nâng cấp)

Việc kết hợp truy xuất lai BM25/RRF, BGE ONNX cross-encoder reranker và LLM Verifier kiểm duyệt trích dẫn nguyên văn giúp cải thiện rõ rệt độ chính xác ở vị trí đầu tiên (`P@1`) và giảm mạnh sản phẩm không phù hợp:

| Tập đánh giá | P@1 | P@3 | P@5 | Tỷ lệ phù hợp trên SP trả về |
| --- | --- | --- | --- | --- |
| **91 câu tiếng Việt cố định** | 43.96% → **57.14%** (+13.18 pp) | 33.33% → **36.63%** | 27.25% → **27.91%** | 56.62% (124/219) → **90.07%** (127/141) |
| **200 nhu cầu mô phỏng** | 39.50% → **53.50%** (+14.00 pp) | 19.00% → **24.50%** | 13.00% → **15.20%** | 31.55% (130/412) → **92.68%** (152/164) |

- **Khoảng tin cậy 95% bootstrap CI của mức tăng P@1:** `[+3.30, +23.08]` điểm % (tập 91) và `[+6.50, +22.00]` điểm % (tập 200).
- **Điểm phù hợp trung bình (thang 0–3, tập 200 nhu cầu):** `1.605` (K=1), `0.732` (K=3), `0.457` (K=5) — vị trí trống tính 0 điểm.

### 2. Diễn tiến theo số lượt hội thoại (40 hội thoại mô phỏng)

| Mốc lượt hội thoại | P@1 | P@3 | P@5 |
| --- | --- | --- | --- |
| Lượt 1 | 30.00% | 20.00% | 13.50% |
| **Lượt 3 (Đỉnh)** | **50.00%** | **24.17%** | **18.00%** |
| Lượt 5 | 35.00% | 14.17% | 10.00% |

*Nhận xét kỹ thuật:* Chất lượng gợi ý đạt đỉnh ở **Lượt 3** sau khi làm rõ các tiêu chí chính và giảm ở Lượt 5 do ràng buộc quá chặt/lệch ngữ cảnh — đây là cơ sở trực tiếp cho chính sách giới hạn số lượt hỏi làm rõ (`MAX_SOFT_SLOT_QUESTIONS = 2`).

### 3. Đánh đổi Chất lượng vs. Độ trễ (CPU ONNX Reranker + Verifier)

| Tập đánh giá | Độ trễ trung vị (Median) | Độ trễ P95 |
| --- | --- | --- |
| **91 câu tiếng Việt cố định** | 4.06s → 20.93s | 11.41s → 33.90s |
| **200 nhu cầu mô phỏng** | 3.03s → 21.00s | 5.24s → 33.18s |

*Ghi chú phương pháp đo:* Nhãn mức độ phù hợp (thang 0–3; mức 2–3 tính là phù hợp nếu không vi phạm ràng buộc cứng; mẫu số K cố định) được chấm tự động theo cơ chế LLM-as-a-judge (chưa qua người chấm độc lập). Cả hai tập câu hỏi đều tham gia quá trình tinh chỉnh/hồi quy nên phản ánh kết quả so sánh nội bộ giữa các cấu hình; độ trễ được đo end-to-end trên CPU cục bộ (ONNX FP32 BGE + Qwen API).

---

## Công nghệ sử dụng

| Tầng | Công nghệ |
| --- | --- |
| **AI / NLP & Retrieval** | Python, `sentence-transformers` (`paraphrase-multilingual-MiniLM-L12-v2`), ChromaDB, NumPy, BM25 + RRF, ONNX Runtime (FP32 BGE Reranker) |
| **Tích hợp LLM** | Qwen (qua OpenAI-compatible SDK — OpenRouter / Alibaba Cloud), Few-shot JSON Extraction, Evidence Verifier |
| **Backend AI & Dữ liệu** | FastAPI, Uvicorn, Pydantic, SQLAlchemy, PyMySQL, Pandas, MySQL 8 |
| **Kiểm thử** | Python `unittest` (catalog matching, chuẩn hóa ràng buộc, verifier guardrails, ONNX/BGE & dialogue parity) |
| **Website hỗ trợ** | Java 17, Spring Boot 4.1.1, Maven Wrapper, Flyway, MySQL 8 |

---

## Cấu trúc thư mục

```text
.
├── ai-service/                         # Dịch vụ AI Chatbot & Gợi ý (Trọng tâm)
│   ├── System_ChatBox/
│   │   ├── main.py                     # FastAPI entrypoint (/chat, /health) & pipeline 2 tầng
│   │   ├── src/
│   │   │   ├── need_extractor.py       # LLM #1: trích xuất slot & ràng buộc cứng
│   │   │   ├── session_manager.py      # Quản lý phiên hội thoại nhiều lượt & action policy
│   │   │   ├── vector_search.py        # Tầng 2: xếp hạng ngữ nghĩa với ChromaDB
│   │   │   ├── category_mapper.py      # Ánh xạ category VI → EN (vector + hints)
│   │   │   ├── color_mapper.py         # Ánh xạ màu VI → EN & taxonomy dùng chung
│   │   │   ├── size_normalization.py   # Parse kích thước sản phẩm từ text tự do
│   │   │   ├── currency.py             # Quy đổi VND ↔ USD
│   │   │   ├── few_shot_examples.py    # Mẫu hội thoại & prompt bám dữ liệu thật
│   │   │   └── catalog_*.py            # Đồng bộ catalog theo phiên bản & runtime binding
│   │   ├── scripts/                    # Pipeline offline (import MySQL, build ChromaDB index)
│   │   ├── tools/                      # Công cụ kiểm tra (Chroma, Qwen API, category mapper)
│   │   ├── tests/                      # Unit tests cho matching, sync, budget & chat flow
│   │   └── requirements.txt
│   └── integration/                    # Lớp truy xuất & kiểm duyệt nâng cao
│       ├── aiu03/                      # Compact MiniLM + BM25/RRF hybrid retrieval & SQL query
│       ├── aiu04/                      # Dialogue engine & LLM verifier kiểm duyệt trích dẫn
│       ├── aiu06/                      # BGE FP32 ONNX cross-encoder reranker chạy local CPU
│       ├── aiu07/                      # Runtime guards, session policy & lifecycle management
│       └── tests/                      # Bộ kiểm thử tích hợp & parity tests
│
├── web-platform/                       # Website Java 17 / Spring Boot & Flyway migrations
└── LICENSE                             # MIT License
```

---

## Chạy nhanh dịch vụ AI (Quick Start)

> **Lưu ý:** File catalog CSV, ChromaDB index tự sinh, model weights ONNX và API key không đưa lên Git.

### 1. Cài đặt môi trường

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

Điền thông tin MySQL, đường dẫn catalog CSV và Qwen API key (OpenRouter hoặc Alibaba Cloud) vào `.env`:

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

### 2. Khởi tạo dữ liệu & build vector index (chạy 1 lần offline)

Chạy từ thư mục `ai-service/System_ChatBox/`:

```bash
python scripts/import_to_mysql.py
python scripts/build_vector_index.py
python scripts/build_category_index.py
```

### 3. Chạy unit test & khởi động API

```bash
# Chạy unit tests
python -m unittest discover -s tests -p "test_*.py"

# Khởi động FastAPI server
uvicorn main:app --host 127.0.0.1 --port 8000 --workers 1
```

Mở `http://127.0.0.1:8000/docs` để test trực tiếp qua Swagger UI.

### Chạy Website hỗ trợ (Tùy chọn)

```powershell
cd web-platform
.\mvnw.cmd test
# Cấu hình các biến môi trường MySQL theo web-platform/.env.example, sau đó chạy:
.\mvnw.cmd spring-boot:run
```

---

## Giấy phép

MIT License — xem chi tiết tại [LICENSE](LICENSE).
