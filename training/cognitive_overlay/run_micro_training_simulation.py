#!/usr/bin/env python3
"""
BlueOcean Phase 5 Micro-Training Simulation (CPU-only, zero external GPU required).

1. Trains an upgraded 8-intent INT8 Router (app/src/main/assets/router_weights.json)
   using a simulated multi-domain end-user prompt corpus (1,600+ examples, 80/20 split).
2. Trains a 2-layer INT8 Micro Neural Verifier MLP (16 -> 24 ReLU -> 1 Sigmoid)
   (app/src/main/assets/verifier_weights.json) on 2,400 simulated (prompt, candidate, sources)
   pairs covering grounding, phantom citations, repetition loops, code defects, tag leaks,
   refusal/hedging, and completeness.

Outputs compact (<30 KB total) INT8 JSON weights consumed directly by CognitiveOverlayEngine.kt.
"""
import json
import math
import os
import random
import re
from collections import Counter
import numpy as np

SEED = 20261230
random.seed(SEED)
np.random.seed(SEED)

REPO_ROOT = os.path.abspath(os.path.join(os.path.dirname(__file__), "..", ".."))
ASSETS_DIR = os.path.join(REPO_ROOT, "app", "src", "main", "assets")
os.makedirs(ASSETS_DIR, exist_ok=True)


# ==============================================================================
# PART 1: 8-INTENT MICRO ROUTER SIMULATION & INT8 TRAINING
# ==============================================================================
INTENTS = [
    "CHAT",
    "WEB_RESEARCH",
    "DEEP_SWARM",
    "CANVAS_BUILD",
    "DEVICE_TOOL",
    "MEMORY_OP",
    "VISION_PHOTO",
    "VAULT_DOC",
]

TEMPLATES = {
    "CHAT": [
        "explain {topic} simply",
        "what is the difference between {a} and {b}",
        "help me brainstorm ideas for {topic}",
        "rewrite this paragraph to sound clearer",
        "give me a short analogy for {topic}",
        "how does {topic} work under the hood",
        "summarize the main idea of {topic}",
        "tell me a quick story about {topic}",
        "why is {topic} important in engineering",
        "walk me through {topic} step by step",
    ],
    "WEB_RESEARCH": [
        "what is the latest news on {topic} today",
        "current price of {topic} right now",
        "search the web for {topic} 2026",
        "who won the game last night in {topic}",
        "latest weather forecast for {city}",
        "find recent reviews of {product}",
        "what happened today with {topic}",
        "look up current specs and pricing for {product}",
        "check live updates on {topic}",
        "recent benchmark results for {product} 2026",
    ],
    "DEEP_SWARM": [
        "/swarm deep research on {topic} and compare all options",
        "deploy an agent swarm to investigate {topic}",
        "do a comprehensive deep research report on {topic}",
        "compare {a} vs {b} vs {c} with full pros cons and citations",
        "thoroughly analyze {topic} across multiple sources",
        "deep dive into {topic} and give me a structured breakdown",
        "swarm this: evaluate {product} against competitors",
        "run multi-agent research on {topic} and verify every claim",
        "investigate {topic} thoroughly with timeline and sources",
        "/plan and research {topic} in depth",
    ],
    "CANVAS_BUILD": [
        "build an interactive {app} web app",
        "create a live 3d visualization of {topic}",
        "code a playable {app} game in html canvas",
        "make an interactive dashboard for {topic}",
        "design a scrubbable timeline animation of {topic}",
        "generate a working calculator simulator for {topic}",
        "render an animated diagram of {topic}",
        "build me a mini app to track {topic}",
        "create an interactive chart and graph for {topic}",
        "make a visual simulator showing {topic}",
    ],
    "DEVICE_TOOL": [
        "set a reminder in {mins} minutes to {action}",
        "add a calendar event tomorrow at {time} for {action}",
        "draft a text message to {person} saying {action}",
        "send an email to {person} about {topic}",
        "did {person} text me check my recent notifications",
        "summarize my missed notifications from today",
        "check my calendar schedule for tomorrow",
        "look up {person} in my contacts",
        "what is my phone battery level and device info",
        "schedule a meeting with {person} on friday at {time}",
    ],
    "MEMORY_OP": [
        "remember that my favorite {item} is {a}",
        "don't forget that I prefer {a} over {b}",
        "save this to your memory: I live in {city}",
        "add to memory that I am working on {topic}",
        "what do you remember about my {item}",
        "list all saved memories about {topic}",
        "update my memory about {item} to {a}",
        "forget what I told you about {item}",
        "note that I always want responses in {a}",
        "keep in mind that my {item} is {a}",
    ],
    "VISION_PHOTO": [
        "analyze this image and read any text",
        "what does this photo show",
        "extract the text from this receipt picture",
        "inspect my latest screenshot",
        "search my photos for {topic}",
        "find pictures from {city} in my gallery",
        "read the sign in this camera photo",
        "identify the objects in this attached picture",
        "ocr this whiteboard photo for me",
        "describe what is in this image",
    ],
    "VAULT_DOC": [
        "search my local vault for {topic}",
        "what does my uploaded pdf say about {topic}",
        "find the section about {topic} in my documents",
        "summarize the document I added to the vault",
        "check my saved files for details on {topic}",
        "quote the paragraph about {topic} from my notes file",
        "look inside my vault documents for {a}",
        "cross reference my uploaded contract on {topic}",
        "what are the key numbers in my local document",
        "search my indexed pdf files for {topic}",
    ],
}

FILLERS = {
    "topic": ["quantum computing", "solid state batteries", "rust ownership", "vulkan shaders", "sqlite fts4", "neural quantization", "solar microgrids", "lora mesh radio", "android ndk", "kotlin coroutines", "fusion energy", "aerodynamics"],
    "a": ["kotlin", "vulkan", "sqlite", "qwen3.5", "lfm3", "dark mode", "short bullet points", "metric units"],
    "b": ["java", "opengl", "realm", "llama3", "gemma", "light mode", "long essays", "imperial units"],
    "c": ["c++20", "metal", "postgres", "phi4", "mistral"],
    "city": ["Huntsville", "Austin", "Miami", "Seattle", "Denver", "Tokyo", "London"],
    "product": ["Snapdragon 8 Elite", "Pixel 10 Pro", "RTX 5090", "BlueOcean", "Framework Laptop", "Steam Deck"],
    "app": ["orbit simulator", "budget tracker", "pomodoro timer", "synth drum machine", "physics sandbox", "weather radar"],
    "mins": ["10", "15", "20", "30", "45", "60"],
    "time": ["9am", "2pm", "3:30pm", "5pm", "10:15am"],
    "action": ["call the dentist", "check the oven", "review the pull request", "pick up groceries", "join standup"],
    "person": ["Alex", "Dr. Smith", "Sarah", "Mom", "Jordan", "Chris"],
    "item": ["programming language", "car", "dog", "editor", "coffee order", "project"],
}

def tokenize(text: str):
    toks = re.findall(r"[a-z0-9_/]+", text.lower())
    bigrams = [f"{toks[i]}_{toks[i+1]}" for i in range(len(toks) - 1)]
    return toks + bigrams

def generate_router_dataset():
    samples = []
    for intent, tpls in TEMPLATES.items():
        for _ in range(220):
            tpl = random.choice(tpls)
            text = tpl.format(**{k: random.choice(v) for k, v in FILLERS.items()})
            # Add occasional conversational prefixes/suffixes
            if random.random() < 0.25:
                text = random.choice(["hey blueocean ", "please ", "can you ", "quick question: "]) + text
            if random.random() < 0.20:
                text = text + random.choice(["?", " please", " thanks", "!"])
            samples.append((text, INTENTS.index(intent)))
    random.shuffle(samples)
    return samples

def train_router():
    samples = generate_router_dataset()
    split = int(len(samples) * 0.8)
    train_s, val_s = samples[:split], samples[split:]

    counts = Counter()
    for text, _ in train_s:
        counts.update(set(tokenize(text)))
    vocab = [w for w, c in counts.most_common(640) if c >= 2]
    w2i = {w: i for i, w in enumerate(vocab)}

    def featurize(ds):
        X = np.zeros((len(ds), len(vocab)), dtype=np.float32)
        y = np.zeros(len(ds), dtype=np.int64)
        for row, (text, label) in enumerate(ds):
            toks = tokenize(text)
            for t in toks:
                idx = w2i.get(t)
                if idx is not None:
                    X[row, idx] += 1.0
            norm = np.linalg.norm(X[row])
            if norm > 0:
                X[row] /= norm
            y[row] = label
        return X, y

    X_tr, y_tr = featurize(train_s)
    X_va, y_va = featurize(val_s)

    C = len(INTENTS)
    D = len(vocab)
    W = np.zeros((C, D), dtype=np.float32)
    b = np.zeros(C, dtype=np.float32)

    lr = 0.8
    reg = 1e-4
    for epoch in range(280):
        logits = X_tr @ W.T + b
        logits -= logits.max(axis=1, keepdims=True)
        probs = np.exp(logits)
        probs /= probs.sum(axis=1, keepdims=True)
        probs[np.arange(len(y_tr)), y_tr] -= 1.0
        probs /= len(y_tr)
        dW = probs.T @ X_tr + reg * W
        db = probs.sum(axis=0)
        W -= lr * dW
        b -= lr * db
        if epoch in (140, 220):
            lr *= 0.5

    # Quantize to INT8 symmetric
    max_abs = float(np.max(np.abs(W))) or 1.0
    scale = max_abs / 127.0
    W_q = np.clip(np.round(W / scale), -127, 127).astype(np.int32)
    W_deq = W_q.astype(np.float32) * scale

    tr_acc = float(np.mean(np.argmax(X_tr @ W_deq.T + b, axis=1) == y_tr))
    va_acc = float(np.mean(np.argmax(X_va @ W_deq.T + b, axis=1) == y_va))

    payload = {
        "version": 2,
        "intents": INTENTS,
        "vocab": vocab,
        "scale": round(scale, 6),
        "weights_int8": W_q.tolist(),
        "bias": [round(float(x), 5) for x in b.tolist()],
        "metrics": {
            "train_accuracy": round(tr_acc, 4),
            "val_accuracy": round(va_acc, 4),
            "samples": len(samples),
        },
    }
    out_path = os.path.join(ASSETS_DIR, "router_weights.json")
    with open(out_path, "w", encoding="utf-8") as f:
        json.dump(payload, f, separators=(",", ":"))
    print(f"[Router] vocab={D} intents={C} train_acc={tr_acc:.4f} val_acc={va_acc:.4f} size={os.path.getsize(out_path)}B")


# ==============================================================================
# PART 2: MICRO NEURAL VERIFIER MLP (16 -> 24 ReLU -> 1 Sigmoid) INT8 TRAINING
# ==============================================================================
# Exact 16 features mirrored 1-to-1 in CognitiveOverlayEngine.extractVerifierFeatures():
#  0: norm_len            min(len(ans)/600, 1.5)
#  1: too_short           1.0 if len(ans) < 20 else 0.0
#  2: prompt_overlap      token overlap ratio with prompt (0..1)
#  3: has_sources         1.0 if sources_count > 0 else 0.0
#  4: valid_cite_ratio    min(valid_cites / max(1, sources_count), 1.0)
#  5: phantom_cite_pen    min(phantom_cites / 3.0, 1.5)
#  6: repetition_ratio    1 - unique_trigrams/total_trigrams (0..1)
#  7: code_defect         1.0 if expect_code and defect else 0.0
#  8: fence_unbalanced    1.0 if odd number of ``` fences else 0.0
#  9: raw_tag_leak        1.0 if <think>, </think>, <tool_call>, <|im_start|> leaked else 0.0
# 10: refusal_hedging     1.0 if boilerplate refusal/cannot-assist phrase else 0.0
# 11: sentence_complete   1.0 if ends with . ! ? ) ` ] " else 0.0
# 12: numeric_specificity min(num_count / 5.0, 1.0)
# 13: structure_score     min((bullet_lines + heading_lines) / 5.0, 1.0)
# 14: widget_valid        1.0 if valid <blueocean_widget> present else 0.0
# 15: word_diversity      unique_words / max(1, total_words)

def simulate_verifier_dataset(n_pairs=1400):
    X_list, y_list = [], []
    pairs = []
    for _ in range(n_pairs):
        has_src = 1.0 if random.random() < 0.55 else 0.0
        # Good grounded candidate
        good = np.array([
            random.uniform(0.25, 1.2),           # norm_len
            0.0,                                 # too_short
            random.uniform(0.35, 0.95),          # prompt_overlap
            has_src,                             # has_sources
            random.uniform(0.35, 1.0) if has_src else 0.0,  # valid_cite_ratio
            0.0,                                 # phantom_cite_pen
            random.uniform(0.0, 0.14),           # repetition_ratio
            0.0,                                 # code_defect
            0.0,                                 # fence_unbalanced
            0.0,                                 # raw_tag_leak
            0.0,                                 # refusal_hedging
            1.0,                                 # sentence_complete
            random.uniform(0.1, 0.9),            # numeric_specificity
            random.uniform(0.2, 0.9),            # structure_score
            1.0 if random.random() < 0.2 else 0.0,
            random.uniform(0.58, 0.92),          # word_diversity
        ], dtype=np.float32)

        # Bad candidate with 1-2 realistic on-device small-LLM failure modes
        bad = good.copy()
        mode = random.choice([
            "phantom_cite", "repetition_loop", "code_defect", "tag_leak",
            "truncated", "too_short", "off_topic", "refusal", "unbalanced_fence"
        ])
        if mode == "phantom_cite":
            bad[3] = 1.0
            bad[4] = random.uniform(0.0, 0.2)
            bad[5] = random.uniform(0.33, 1.5)
        elif mode == "repetition_loop":
            bad[6] = random.uniform(0.45, 0.95)
            bad[15] = random.uniform(0.12, 0.35)
        elif mode == "code_defect":
            bad[7] = 1.0
        elif mode == "tag_leak":
            bad[9] = 1.0
        elif mode == "truncated":
            bad[11] = 0.0
            bad[0] = random.uniform(0.05, 0.3)
        elif mode == "too_short":
            bad[0] = random.uniform(0.01, 0.04)
            bad[1] = 1.0
            bad[13] = 0.0
        elif mode == "off_topic":
            bad[2] = random.uniform(0.0, 0.12)
            bad[12] = 0.0
        elif mode == "refusal":
            bad[10] = 1.0
            bad[2] = random.uniform(0.05, 0.25)
        elif mode == "unbalanced_fence":
            bad[8] = 1.0
            bad[11] = 0.0

        # Small realistic Gaussian noise on continuous features
        for idx in (0, 2, 6, 12, 13, 15):
            good[idx] = float(np.clip(good[idx] + random.gauss(0, 0.03), 0.0, 1.5))
            bad[idx] = float(np.clip(bad[idx] + random.gauss(0, 0.03), 0.0, 1.5))

        X_list.append(good); y_list.append(1.0)
        X_list.append(bad);  y_list.append(0.0)
        pairs.append((good, bad))

    return np.array(X_list, dtype=np.float32), np.array(y_list, dtype=np.float32), pairs

def sigmoid(z):
    return 1.0 / (1.0 + np.exp(-np.clip(z, -20.0, 20.0)))

def train_verifier():
    X, y, pairs = simulate_verifier_dataset(1400)
    split = int(len(pairs) * 0.8)
    X_tr, y_tr = X[: split * 2], y[: split * 2]
    val_pairs = pairs[split:]

    in_dim, hid_dim = 16, 24
    W1 = np.random.randn(hid_dim, in_dim).astype(np.float32) * math.sqrt(2.0 / in_dim)
    b1 = np.zeros(hid_dim, dtype=np.float32)
    W2 = np.random.randn(1, hid_dim).astype(np.float32) * math.sqrt(2.0 / hid_dim)
    b2 = np.zeros(1, dtype=np.float32)

    # Adam optimizer
    params = [W1, b1, W2, b2]
    m = [np.zeros_like(p) for p in params]
    v = [np.zeros_like(p) for p in params]
    lr = 0.02
    reg = 1e-4

    for step in range(1, 501):
        z1 = X_tr @ W1.T + b1
        h1 = np.maximum(0.0, z1)
        z2 = (h1 @ W2.T + b2).squeeze(-1)
        p = sigmoid(z2)

        dz2 = ((p - y_tr) / len(y_tr))[:, None]
        dW2 = dz2.T @ h1 + reg * W2
        db2 = dz2.sum(axis=0)

        dh1 = dz2 @ W2
        dz1 = dh1 * (z1 > 0).astype(np.float32)
        dW1 = dz1.T @ X_tr + reg * W1
        db1 = dz1.sum(axis=0)

        grads = [dW1, db1, dW2, db2]
        for i, (param, g) in enumerate(zip(params, grads)):
            m[i] = 0.9 * m[i] + 0.1 * g
            v[i] = 0.999 * v[i] + 0.001 * (g * g)
            m_hat = m[i] / (1.0 - 0.9 ** step)
            v_hat = v[i] / (1.0 - 0.999 ** step)
            param -= lr * m_hat / (np.sqrt(v_hat) + 1e-8)

    # Quantize W1, W2 to INT8 symmetric
    s1 = (float(np.max(np.abs(W1))) or 1.0) / 127.0
    W1_q = np.clip(np.round(W1 / s1), -127, 127).astype(np.int32)
    W1_deq = W1_q.astype(np.float32) * s1

    s2 = (float(np.max(np.abs(W2))) or 1.0) / 127.0
    W2_q = np.clip(np.round(W2 / s2), -127, 127).astype(np.int32)
    W2_deq = W2_q.astype(np.float32) * s2

    def infer(x):
        h = np.maximum(0.0, x @ W1_deq.T + b1)
        return float(sigmoid((h @ W2_deq.T + b2).squeeze()))

    wins = sum(1 for g, b in val_pairs if infer(g) > infer(b))
    pair_acc = wins / len(val_pairs)

    payload = {
        "version": 1,
        "input_dim": in_dim,
        "hidden_dim": hid_dim,
        "scale1": round(s1, 6),
        "w1_int8": W1_q.tolist(),
        "b1": [round(float(x), 5) for x in b1.tolist()],
        "scale2": round(s2, 6),
        "w2_int8": W2_q.squeeze(0).tolist(),
        "b2": round(float(b2[0]), 5),
        "metrics": {
            "val_pairwise_accuracy": round(pair_acc, 4),
            "simulated_pairs": len(pairs),
        },
    }
    out_path = os.path.join(ASSETS_DIR, "verifier_weights.json")
    with open(out_path, "w", encoding="utf-8") as f:
        json.dump(payload, f, separators=(",", ":"))
    print(f"[Verifier] 16->24->1 INT8 val_pairwise_acc={pair_acc:.4f} size={os.path.getsize(out_path)}B")

if __name__ == "__main__":
    train_router()
    train_verifier()
