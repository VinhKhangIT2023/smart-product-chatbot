# AI Service — Conversational Product Advisor

Python/FastAPI recommendation and conversational chatbot service.

## Modules

- **`System_ChatBox/`** — FastAPI server (`main.py`), multi-turn dialogue state manager, LLM need extractor, cross-lingual VI→EN attribute mappers (category, color, size, currency), ChromaDB semantic ranking, offline index builders (`scripts/`), and unit tests (`tests/`).
- **`integration/`** — Extended retrieval and verification modules:
  - `aiu03/`: Compact MiniLM + BM25/RRF hybrid retrieval and SQL query layer.
  - `aiu04/`: Generation-bound dialogue engine and verbatim-quote LLM verifier.
  - `aiu06/`: Local CPU FP32 ONNX BGE cross-encoder reranker with resource gates.
  - `aiu07/`: Runtime guards, session policy, and lifecycle management.
  - `tests/`: Automated unit and parity test suites.

See the root [README.md](../README.md) for architecture details and setup instructions.
