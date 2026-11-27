# Embedding 加速调研：iGPU / NPU 值不值得

> 日期：2026-11-27
> 结论：**当前模型导出下，iGPU 与 NPU 都不可用/更慢；保持 JVM 内 ONNX CPU 是最简方案。**

## 硬件与软件

| 项 | 值 |
|---|---|
| CPU | Intel Core Ultra 7 155H，22 线程 |
| iGPU | Intel Arc Graphics（Meteor Lake，8 Xe 核） |
| NPU | Intel AI Boost |
| OpenVINO | 2026.4.1（Python），设备枚举 `['CPU','GPU','NPU']` |
| 模型 | Qwen3-Embedding-0.6B，`model_int8.onnx`（QDQ 量化） |
| 测试输入 | 单条 query ~25 token；文档 512 token；batch 1 / 8 |

## 方法

用 OpenVINO 直接读取现有 ONNX（`core.read_model` + `save_model` 转 IR），
CPU/GPU/NPU 分别 `compile_model`，喂相同 `input_ids/attention_mask/position_ids`
与 28 层空 `past_key_values [1,8,0,128]`。每组预热 2 次后计时。

## 实测结果

| 设备 | 单条 query (25 tok) | 文档 (1×512) | 文档 (8×512) | 结果 |
|---|---|---|---|---|
| **JVM ONNX Runtime CPU（现方案）** | **16.5 ms** | ~200 ms/chunk | — | 2000 chunk 入库 6.8 分钟 |
| OpenVINO CPU | 166 ms | 2917 ms | 25.4 s | 慢约 15 倍 |
| OpenVINO iGPU | 935 ms | 14578 ms | 115.9 s | 慢约 50–70 倍 |
| OpenVINO NPU | — | — | — | **编译失败** |

NPU 报错：

```
Reshape node '/model/layers.0/attn/q_norm/Reshape_1':
expected exactly 1 dynamic output bound dimension, got 2
```

即使把输入 reshape 成静态 `[1,512]`，CPU 仍是 3.1 s/条，说明瓶颈不是动态 shape，
而是 **QDQ 量化图在 OpenVINO 里没有被有效融合**（Java ONNX Runtime 走 QLinear 算子，
效率高得多）。

## 为什么 iGPU 可能本来就不占优

- 0.6B 模型在 512 token 下是**内存带宽受限**，iGPU 与 CPU 共享 LPDDR5x；
- 入库时 CPU 已经跑满约 16 核（2000 chunk 总 CPU 时间 106 分钟 / 墙钟 6.8 分钟）；
- NPU 面向低功耗推理，不适合批量 embedding，且对动态 shape/量化图支持有限。

## 如果一定要上 iGPU/NPU，需要付出什么

| 路线 | 额外依赖 | 预计工作量 | 风险 |
|---|---|---|---|
| optimum-intel 原生导出 OpenVINO IR（int8/NNCF） | 重下 HF 权重 ~1.2GB、transformers/optimum、torch | 1–2 天 | 可能仍不如 CPU；需重做 Java 调用层 |
| GGUF + llama.cpp（Vulkan / OpenVINO backend） | 修好本机 llama.cpp soname、下载 ~640MB GGUF | 半天–1 天 | llama.cpp 的 OpenVINO backend 实验性；Vulkan 在 Intel 核显上常慢于 CPU |
| ONNX Runtime OpenVINO EP | Python 侧车、额外 ~50MB | 半天 | 仍是 QDQ 图；且必须放弃“JVM 内嵌” |

## 建议

**第一跳与课程 demo 保持 CPU 方案**：

- 查询 16.5 ms，用户无感；
- 入库 2000 chunk 6.8 分钟，是一次性成本；
- 不引入 Python/守护进程，`scripts/run.sh` 一条命令可复现；
- 若以后要导入全量 2.3 万 chunk，可接受 70–80 分钟，或按主题筛选。

把“尝试 iGPU/NPU 但实测不划算”写进项目文档，本身就是一条可量化的工程结论，
比硬上一条不稳定链路更适合答辩。
