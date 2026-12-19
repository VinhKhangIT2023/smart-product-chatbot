"""Explicit, hash-checked local model loader for target CLI and test runners."""
import os
import shutil
import socket

from build_baseline_guarded import PROJECT, MODEL_PATH, model_preflight, forbid_network
from src.catalog_validation import require


def load_model():
    model_files=model_preflight()
    require(shutil.disk_usage(PROJECT).free>=5*1024**3,'CATALOG_BUILD_DISK_LOW')
    os.environ.update(HF_HUB_OFFLINE='1',TRANSFORMERS_OFFLINE='1',HF_HUB_DISABLE_TELEMETRY='1',ANONYMIZED_TELEMETRY='False')
    originals=(socket.socket.connect,socket.socket.connect_ex,socket.create_connection,socket.getaddrinfo)
    try:
        socket.socket.connect=forbid_network;socket.socket.connect_ex=forbid_network
        socket.create_connection=forbid_network;socket.getaddrinfo=forbid_network
        import torch
        from sentence_transformers import SentenceTransformer
        torch.set_num_threads(4)
        model=SentenceTransformer(str(MODEL_PATH),device='cpu',local_files_only=True,trust_remote_code=False,
                                   token=False,model_kwargs={'use_safetensors':True})
        require(model.max_seq_length==128 and model.get_sentence_embedding_dimension()==384,'CATALOG_MODEL_REGIMEN_CHANGED')
        return model,model_files
    finally:
        socket.socket.connect,socket.socket.connect_ex,socket.create_connection,socket.getaddrinfo=originals
