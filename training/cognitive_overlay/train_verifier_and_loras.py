#!/usr/bin/env python3
"""
BlueOcean Cognitive Overlay — Turnkey GPU Training & Export Pipeline
====================================================================
Trains:
  1. Model-Agnostic Layer-4 Text Verifier / Process Reward Model (Qwen2.5-0.5B or SmolLM2-360M)
     -> Works with ANY swappable base model (Qwen3.5, LFM3, Gemma, BitNet) because it scores
        plain-text (prompt, candidate) pairs and outputs strict PASS/FIX JSON verdicts.
  2. Per-Family Layer-5 Specialist Micro-LoRAs (rank=16, ~15-25 MB GGUF adapters) for Qwen3.5:
     - blueocean-tools.gguf   (exact schema tool-calling across BlueOcean's 20+ tools)
     - blueocean-canvas.gguf  (offline HTML5 + BO.* runtime interactive builds)
     - blueocean-research.gguf (strictly cited Deep Research synthesis)

Requirements (run on an NVIDIA GPU: RTX 3090/4090, Colab A100/T4, or RunPod):
    pip install unsloth trl datasets peft accelerate bitsandbytes

Usage:
    python3 training/cognitive_overlay/train_verifier_and_loras.py \\
        --mode verifier --base_model Qwen/Qwen2.5-0.5B-Instruct --dataset data/verifier_train.jsonl --out_dir out/verifier

    python3 training/cognitive_overlay/train_verifier_and_loras.py \\
        --mode lora --task_tag tools --base_model Qwen/Qwen3.5-2B --dataset data/tools_train.jsonl --out_dir out/lora_tools
"""
import argparse
import json
import os


def main():
    parser = argparse.ArgumentParser(description="Train BlueOcean Layer-4 Verifier or Layer-5 Specialist Micro-LoRA")
    parser.add_argument("--mode", choices=["verifier", "lora"], required=True)
    parser.add_argument("--task_tag", default="tools", choices=["tools", "canvas", "research"])
    parser.add_argument("--base_model", required=True)
    parser.add_argument("--dataset", required=True, help="JSONL file with {'messages': [...]} chat examples")
    parser.add_argument("--out_dir", required=True)
    parser.add_argument("--epochs", type=int, default=3)
    parser.add_argument("--rank", type=int, default=16)
    parser.add_argument("--lr", type=float, default=2e-4)
    args = parser.parse_args()

    try:
        import torch
        from datasets import load_dataset
        from unsloth import FastLanguageModel
        from trl import SFTTrainer, SFTConfig
    except ImportError as exc:
        raise SystemExit(
            f"Missing GPU training dependency ({exc}). Install with:\n"
            "  pip install unsloth trl datasets peft accelerate bitsandbytes"
        )

    os.makedirs(args.out_dir, exist_ok=True)
    model, tokenizer = FastLanguageModel.from_pretrained(
        model_name=args.base_model,
        max_seq_length=4096,
        dtype=None,
        load_in_4bit=True,
    )

    model = FastLanguageModel.get_peft_model(
        model,
        r=args.rank,
        target_modules=["q_proj", "k_proj", "v_proj", "o_proj", "gate_proj", "up_proj", "down_proj"],
        lora_alpha=args.rank,
        lora_dropout=0.0,
        bias="none",
        use_gradient_checkpointing="unsloth",
        random_state=42,
    )

    ds = load_dataset("json", data_files=args.dataset, split="train")

    def format_row(example):
        return {"text": tokenizer.apply_chat_template(example["messages"], tokenize=False, add_generation_prompt=False)}

    ds = ds.map(format_row)

    trainer = SFTTrainer(
        model=model,
        tokenizer=tokenizer,
        train_dataset=ds,
        args=SFTConfig(
            output_dir=args.out_dir,
            per_device_train_batch_size=4,
            gradient_accumulation_steps=4,
            num_train_epochs=args.epochs,
            learning_rate=args.lr,
            bf16=torch.cuda.is_bf16_supported(),
            fp16=not torch.cuda.is_bf16_supported(),
            logging_steps=10,
            optim="adamw_8bit",
            lr_scheduler_type="cosine",
            warmup_ratio=0.05,
            save_strategy="epoch",
        ),
    )
    trainer.train()

    if args.mode == "verifier":
        # Merge and export standalone Q4_K_M GGUF verifier (~250 MB)
        model.save_pretrained_gguf(args.out_dir, tokenizer, quantization_method="q4_k_m")
        print(f"Exported standalone Verifier PRM GGUF to {args.out_dir}")
    else:
        # Save compact LoRA adapter (~15-25 MB) + BlueOcean manifest.json entry
        lora_dir = os.path.join(args.out_dir, f"blueocean_{args.task_tag}_lora")
        model.save_pretrained(lora_dir)
        tokenizer.save_pretrained(lora_dir)
        manifest = {
            "adapters": [
                {
                    "family": "QWEN3_5",
                    "task_tag": args.task_tag,
                    "file": f"blueocean_{args.task_tag}_lora.gguf",
                    "scale": 0.85,
                }
            ]
        }
        with open(os.path.join(args.out_dir, "manifest.json"), "w", encoding="utf-8") as f:
            json.dump(manifest, f, indent=2)
        print(
            f"Saved PEFT LoRA adapter to {lora_dir}.\n"
            f"Convert to llama.cpp GGUF LoRA with:\n"
            f"  python3 llama.cpp/convert_lora_to_gguf.py {lora_dir} --outfile {args.out_dir}/blueocean_{args.task_tag}_lora.gguf --outtype q8_0"
        )


if __name__ == "__main__":
    main()
