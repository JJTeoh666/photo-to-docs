"""Quantises the split PP-FormulaNet_plus-S models (split_loop.py output) for the phone.

Variants (written to --out/<variant>/):
  int8      dynamic int8 weights: MatMul and Gather in the step model; MatMul and Conv in the encoder
  int8mm    like int8, but the encoder keeps fp32 convolutions (MatMul only)
  w8        like int8mm, plus convolution weights stored as per-channel int8 with a DequantizeLinear in front
            (weight-only: the convolution itself still runs in fp32, so it is as fast and nearly as exact as fp32)
  w8nbits   w8 encoder + nbits step
  nbits     4-bit blocks (MatMulNBits / GatherBlockQuantized) for the 50,000-token output layer and embedding,
            int8 for the other step weights, encoder as int8mm

    python quantize.py --split benchmark/formula/onnx/split --out benchmark/formula/onnx --variants int8,int8mm,nbits
"""
import argparse, pathlib, shutil, tempfile
import onnx
from onnxruntime.quantization import quantize_dynamic, QuantType

ap = argparse.ArgumentParser(); ap.add_argument('--split', required=True); ap.add_argument('--out', required=True)
ap.add_argument('--variants', default='int8,int8mm,nbits'); ap.add_argument('--block', type=int, default=32)
a = ap.parse_args()
split = pathlib.Path(a.split)


def constants_to_initializers(src, dst):
    """paddle2onnx writes weights as Constant nodes, which the quantiser skips; make them initializers."""
    from onnx import numpy_helper
    m = onnx.load(str(src))
    keep = []
    for n in m.graph.node:
        if n.op_type == 'Constant' and len(n.attribute) == 1 and n.attribute[0].name == 'value' and len(n.attribute[0].t.dims) >= 2:
            m.graph.initializer.append(numpy_helper.from_array(numpy_helper.to_array(n.attribute[0].t), n.output[0]))
        else:
            keep.append(n)
    del m.graph.node[:]
    m.graph.node.extend(keep)
    onnx.save(m, str(dst))


def dyn(src, dst, ops, exclude=()):
    if src.name == 'encoder.onnx':
        tmp = pathlib.Path(tempfile.mkdtemp()) / 'encoder-init.onnx'
        constants_to_initializers(src, tmp)
        src = tmp
    quantize_dynamic(str(src), str(dst), weight_type=QuantType.QInt8, op_types_to_quantize=list(ops),
                     nodes_to_exclude=list(exclude), per_channel=False, extra_options={'MatMulConstBOnly': True})


def big_vocab_nodes(model_path):
    m = onnx.load(str(model_path), load_external_data=False)
    init = {x.name: list(x.dims) for x in m.graph.initializer}
    return [n.name for n in m.graph.node if n.op_type in ('MatMul', 'Gather') and any(50000 in init.get(i, []) for i in n.input)]


def conv_weights_int8(src, dst):
    import numpy as np
    from onnx import numpy_helper, helper, TensorProto
    m = onnx.load(str(src))
    init = {x.name: x for x in m.graph.initializer}
    users = {}
    for n in m.graph.node:
        for i in n.input: users.setdefault(i, []).append(n)
    new_nodes, count = [], 0
    for n in m.graph.node:
        if n.op_type == 'Conv' and len(n.input) > 1 and n.input[1] in init:
            name = n.input[1]
            if all(u.op_type == 'Conv' for u in users[name]) and name in init:
                w = numpy_helper.to_array(init[name]).astype(np.float32)
                scale = np.abs(w.reshape(w.shape[0], -1)).max(axis=1) / 127.0
                scale[scale == 0] = 1.0
                q = np.clip(np.round(w / scale.reshape(-1, *[1] * (w.ndim - 1))), -127, 127).astype(np.int8)
                m.graph.initializer.remove(init.pop(name))
                m.graph.initializer.extend([numpy_helper.from_array(q, name + '_q'), numpy_helper.from_array(scale.astype(np.float32), name + '_scale'),
                                            numpy_helper.from_array(np.zeros(w.shape[0], dtype=np.int8), name + '_zero')])
                new_nodes.append(helper.make_node('DequantizeLinear', [name + '_q', name + '_scale', name + '_zero'], [name], axis=0, name=name + '_dq'))
                count += 1
    rest = list(m.graph.node); del m.graph.node[:]; m.graph.node.extend(new_nodes + rest)
    onnx.save(m, str(dst))
    print('weight-only int8 convolutions:', count)


for variant in a.variants.split(','):
    out = pathlib.Path(a.out) / variant
    out.mkdir(parents=True, exist_ok=True)
    if variant == 'int8':
        dyn(split / 'encoder.onnx', out / 'encoder.onnx', ['MatMul', 'Conv'])
        dyn(split / 'step.onnx', out / 'step.onnx', ['MatMul', 'Gather'])
    elif variant == 'int8mm':
        dyn(split / 'encoder.onnx', out / 'encoder.onnx', ['MatMul'])
        dyn(split / 'step.onnx', out / 'step.onnx', ['MatMul', 'Gather'])
    elif variant in ('w8', 'w8nbits'):
        with tempfile.TemporaryDirectory() as tmp:
            first = pathlib.Path(tmp) / 'encoder-mm.onnx'
            dyn(split / 'encoder.onnx', first, ['MatMul'])
            conv_weights_int8(first, out / 'encoder.onnx')
        if variant == 'w8':
            dyn(split / 'step.onnx', out / 'step.onnx', ['MatMul', 'Gather'])
        else:
            nb = pathlib.Path(a.out) / 'nbits' / 'step.onnx'
            if not nb.exists(): raise SystemExit('run the nbits variant first')
            shutil.copy(nb, out / 'step.onnx')
    elif variant == 'nbits':
        from onnxruntime.quantization.matmul_nbits_quantizer import MatMulNBitsQuantizer, DefaultWeightOnlyQuantConfig
        dyn(split / 'encoder.onnx', out / 'encoder.onnx', ['MatMul'])
        vocab = big_vocab_nodes(split / 'step.onnx')
        print('4-bit nodes:', vocab)
        with tempfile.TemporaryDirectory() as tmp:
            first = pathlib.Path(tmp) / 'step-int8.onnx'
            dyn(split / 'step.onnx', first, ['MatMul', 'Gather'], exclude=vocab)
            model = onnx.load(str(first))
            cfg = DefaultWeightOnlyQuantConfig(block_size=a.block, is_symmetric=True, op_types_to_quantize=('MatMul', 'Gather'),
                                               quant_axes=(('MatMul', 0), ('Gather', 1)))
            q = MatMulNBitsQuantizer(model, block_size=a.block, is_symmetric=True, nodes_to_exclude=[
                n.name for n in model.graph.node if n.op_type in ('MatMul', 'Gather') and n.name not in vocab], algo_config=cfg,
                op_types_to_quantize=('MatMul', 'Gather'), quant_axes=(('MatMul', 0), ('Gather', 1)))
            q.process()
            q.model.save_model_to_file(str(out / 'step.onnx'))
    else:
        raise SystemExit(f'unknown variant {variant}')
    for f in sorted(out.glob('*.onnx')): print(variant, f.name, round(f.stat().st_size / 1e6, 1), 'MB')
