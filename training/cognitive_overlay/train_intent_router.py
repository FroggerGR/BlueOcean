#!/usr/bin/env python3
"""
BlueOcean Cognitive Overlay — Layer 1 Lightweight Intent Router Trainer
=======================================================================
Trains a compact, ultra-fast (<200 KB quantized) char/word n-gram linear/MLP classifier
on BlueOcean's 7 routing intents (chat, search, tool, memory, canvas, swarm, quick_write)
using pure NumPy (zero GPU required, runs in seconds) and exports portable JSON/INT8 weights
ready for Android on-device inference.

Usage:
    python3 training/cognitive_overlay/train_intent_router.py --out router_weights.json
"""
import argparse
import json
import math
import re
from collections import Counter
import numpy as np

INTENTS = ["chat", "search", "tool", "memory", "canvas", "swarm", "quick_write"]

SEED_DATASET = [
    # chat
    ("explain how quantum tunneling works", "chat"),
    ("write a short poem about the ocean", "chat"),
    ("what is the difference between tcp and udp", "chat"),
    ("help me brainstorm names for a coffee shop", "chat"),
    ("translate hello friend into spanish", "chat"),
    ("how does photosynthesis convert sunlight", "chat"),
    # search
    ("what is the latest news on spacex today", "search"),
    ("current weather in huntsville alabama", "search"),
    ("who won the game last night", "search"),
    ("latest release notes for android 16", "search"),
    ("current price of bitcoin today", "search"),
    ("check live flight status for delta 402", "search"),
    # tool
    ("schedule a dentist appointment on my calendar tomorrow at 2pm", "tool"),
    ("set a timer for 15 minutes", "tool"),
    ("remind me in 30 minutes to call mom", "tool"),
    ("draft an email to alex about the project timeline", "tool"),
    ("text sarah that i am running ten minutes late", "tool"),
    ("check my missed messages and recent notifications", "tool"),
    ("find photos of my truck from last summer", "tool"),
    # memory
    ("remember that i prefer kotlin over java", "memory"),
    ("don't forget my dog's name is max", "memory"),
    ("save to memory that i live in alabama", "memory"),
    ("what do you remember about my work", "memory"),
    ("forget that old address from memory", "memory"),
    ("keep in mind that i like concise answers", "memory"),
    # canvas
    ("build an interactive mortgage calculator with sliders", "canvas"),
    ("create an html5 solar system simulation", "canvas"),
    ("build a playable snake game in canvas", "canvas"),
    ("draw an interactive dashboard comparing battery types", "canvas"),
    ("animate a sine wave visualizer with controls", "canvas"),
    ("create a chart comparing model speeds", "canvas"),
    # swarm
    ("/swarm deep research solid state batteries 2026", "swarm"),
    ("do deep research comparing lithium iron phosphate vs sodium ion", "swarm"),
    ("comprehensive report on local llm quantization methods", "swarm"),
    ("/gauntlet audit my architecture and build a full plan", "swarm"),
    ("compare apple siri claude chatgpt and grok in detail", "swarm"),
    ("research and build a detailed timeline of apollo missions", "swarm"),
    # quick_write
    ("quick write a polite decline to this meeting invite", "quick_write"),
    ("rewrite this message to sound more professional", "quick_write"),
    ("draft a reply to this text saying thanks", "quick_write"),
    ("insert into this text box a short summary", "quick_write"),
    ("polish my email draft right here", "quick_write"),
    ("reply to this email confirming friday works", "quick_write"),
]


def tokenize(text: str):
    words = re.findall(r"[a-z0-9/']+", text.lower())
    feats = list(words)
    for i in range(len(words) - 1):
        feats.append(f"{words[i]}_{words[i+1]}")
    return feats


def train_router(epochs: int = 250, lr: float = 0.25, l2: float = 1e-4):
    vocab_counter = Counter()
    for text, _ in SEED_DATASET:
        vocab_counter.update(tokenize(text))
    vocab = sorted(vocab_counter.keys())
    v2i = {w: i for i, w in enumerate(vocab)}

    X = np.zeros((len(SEED_DATASET), len(vocab)), dtype=np.float32)
    y = np.zeros(len(SEED_DATASET), dtype=np.int64)
    for row, (text, label) in enumerate(SEED_DATASET):
        for f in tokenize(text):
            if f in v2i:
                X[row, v2i[f]] = 1.0
        norm = np.linalg.norm(X[row])
        if norm > 0:
            X[row] /= norm
        y[row] = INTENTS.index(label)

    rng = np.random.default_rng(42)
    W = rng.normal(0, 0.05, size=(len(vocab), len(INTENTS))).astype(np.float32)
    b = np.zeros(len(INTENTS), dtype=np.float32)

    for _ in range(epochs):
        logits = X @ W + b
        logits -= logits.max(axis=1, keepdims=True)
        probs = np.exp(logits)
        probs /= probs.sum(axis=1, keepdims=True)

        grad = probs.copy()
        grad[np.arange(len(y)), y] -= 1.0
        grad /= len(y)

        W -= lr * (X.T @ grad + l2 * W)
        b -= lr * grad.sum(axis=0)

    preds = (X @ W + b).argmax(axis=1)
    acc = float((preds == y).mean())
    return vocab, W, b, acc


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--out", default="router_weights.json")
    args = parser.parse_args()

    vocab, W, b, acc = train_router()
    scale = float(np.max(np.abs(W))) / 127.0 if np.max(np.abs(W)) > 0 else 1.0
    W_int8 = np.clip(np.round(W / scale), -127, 127).astype(int).tolist()

    payload = {
        "format": "blueocean_intent_router_int8_v1",
        "intents": INTENTS,
        "vocab": vocab,
        "weight_scale": scale,
        "weights_int8": W_int8,
        "bias": [round(float(x), 5) for x in b],
        "train_accuracy": round(acc, 4),
    }
    with open(args.out, "w", encoding="utf-8") as f:
        json.dump(payload, f)
    print(f"Trained BlueOcean Layer-1 Intent Router: vocab={len(vocab)}, classes={len(INTENTS)}, train_acc={acc:.4f}, saved={args.out}")


if __name__ == "__main__":
    main()
