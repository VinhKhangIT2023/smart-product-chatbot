"""Same pinned tokenizer.json/Rust backend without importing the model framework."""
import json
from pathlib import Path

class PinnedTokenizer:
    @classmethod
    def from_pretrained(cls,root,**kwargs):
        if kwargs!=dict(local_files_only=True,trust_remote_code=False,token=False):raise ValueError('TOKENIZER_OPTIONS_CHANGED')
        return cls(root)

    def __init__(self,root):
        from tokenizers import Tokenizer
        config=json.loads((Path(root)/'tokenizer_config.json').read_bytes())
        if config['tokenizer_class']!='XLMRobertaTokenizer' or config['pad_token']!='<pad>':raise ValueError('TOKENIZER_CONFIG_CHANGED')
        self.backend=Tokenizer.from_file(str(Path(root)/'tokenizer.json'))
        if self.backend.token_to_id(config['pad_token'])!=1:raise ValueError('TOKENIZER_PADDING_CHANGED')

    def __call__(self,pairs,*,padding,truncation,max_length,return_tensors):
        if (padding,truncation,return_tensors)!=(True,True,'np'):raise ValueError('TOKENIZER_CALL_CHANGED')
        import numpy as np
        self.backend.enable_truncation(max_length=max_length,strategy='longest_first',direction='right')
        self.backend.enable_padding(direction='right',pad_id=1,pad_type_id=0,pad_token='<pad>')
        values=self.backend.encode_batch([tuple(p) for p in pairs],add_special_tokens=True)
        return dict(input_ids=np.array([v.ids for v in values],dtype=np.int64),
            attention_mask=np.array([v.attention_mask for v in values],dtype=np.int64))
