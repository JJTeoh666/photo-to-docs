"""Builds a KV-cache decoder for pix2text-mfr (MIT, breezedeus/pix2text-mfr) from its published decoder_model.onnx.

The published decoder (TrOCR-style, 6 layers, d_model 256, 8 heads, 1,200 tokens) has no cache: every new token re-runs
the whole sequence, so decoding is quadratic. No PyTorch weights are published, so this script reads the weights out of
the ONNX file and writes two new graphs with the same maths:

  p2t-cross.onnx  encoder_hidden_states [1, S, 384] -> cross_k_i, cross_v_i [1, 8, S, 32] for the 6 layers (once per
                  equation)
  p2t-step.onnx   input_id [1, 1], past_k_i / past_v_i [1, 8, P, 32], cross_k_i / cross_v_i
                  -> logits [1, 1200], token [1] (argmax, first maximum), prob [1] (softmax maximum),
                     present_k_i / present_v_i [1, 8, P + 1, 32]
                  The cache starts as one slot of zeros (P = 1 before the first token): a dummy that attention
                  masks out, so the app never has to create an empty tensor.

The encoder (encoder_model.onnx) is unchanged. Usage:
    python p2t_kv.py --decoder <decoder_model.onnx> --out <dir>
"""
import argparse, pathlib
import numpy as np
import onnx
from onnx import TensorProto, helper, numpy_helper

LAYERS, D, HEADS, HEAD, FFN, VOCAB, ENC = 6, 256, 8, 32, 1024, 1200, 384
POSITION_OFFSET = 2  # TrOCRLearnedPositionalEmbedding
EPS = 1e-5


def read_weights(path):
    """Names every weight: MatMul weights by the named bias added right after them, the output layer by its shape."""
    m = onnx.load(path)
    init = {i.name: numpy_helper.to_array(i) for i in m.graph.initializer}
    consumers = {}
    for n in m.graph.node:
        for x in n.input:
            consumers.setdefault(x, []).append(n)
    w = {k.replace('decoder.model.decoder.', ''): v for k, v in init.items() if k.startswith('decoder.')}
    for n in m.graph.node:
        if n.op_type != 'MatMul' or n.input[1] not in init or n.input[1].startswith('decoder.'):
            continue
        weight = init[n.input[1]]
        if weight.shape == (D, VOCAB):
            w['output_projection.weight'] = weight
            continue
        adds = [c for c in consumers.get(n.output[0], []) if c.op_type == 'Add']
        bias = [x for a in adds for x in a.input if x.endswith('.bias') and x in init]
        assert len(bias) == 1, f'no bias after {n.name}'
        w[bias[0].replace('decoder.model.decoder.', '').replace('.bias', '.weight')] = weight
    for i in range(LAYERS):
        for part in ('self_attn', 'encoder_attn'):
            for p in ('q_proj', 'k_proj', 'v_proj', 'out_proj'):
                assert f'layers.{i}.{part}.{p}.weight' in w, f'missing layers.{i}.{part}.{p}.weight'
        assert f'layers.{i}.fc1.weight' in w and f'layers.{i}.fc2.weight' in w
    assert 'output_projection.weight' in w
    return w


class Graph:
    def __init__(self, weights):
        self.w, self.nodes, self.inits, self.used, self.n = weights, [], [], set(), 0

    def name(self, hint):
        self.n += 1
        return f'{hint}_{self.n}'

    def weight(self, key):
        if key not in self.used:
            self.used.add(key)
            self.inits.append(numpy_helper.from_array(np.ascontiguousarray(self.w[key].astype(np.float32)), key))
        return key

    def const(self, value, dtype=np.int64):
        name = self.name('c')
        self.inits.append(numpy_helper.from_array(np.array(value, dtype=dtype), name))
        return name

    def op(self, op_type, inputs, hint=None, outputs=None, **attrs):
        outs = outputs or [self.name(hint or op_type.lower())]
        self.nodes.append(helper.make_node(op_type, inputs, outs, **attrs))
        return outs[0] if len(outs) == 1 else outs

    def linear(self, x, key, bias=True):
        y = self.op('MatMul', [x, self.weight(key + '.weight')])
        return self.op('Add', [y, self.weight(key + '.bias')]) if bias else y

    def norm(self, x, key):
        return self.op('LayerNormalization', [x, self.weight(key + '.weight'), self.weight(key + '.bias')], axis=-1, epsilon=EPS)

    def heads(self, x):
        """[1, T, 256] -> [1, 8, T, 32]"""
        r = self.op('Reshape', [x, self.const([1, -1, HEADS, HEAD])])
        return self.op('Transpose', [r], perm=[0, 2, 1, 3])

    def merge(self, x):
        """[1, 8, T, 32] -> [1, T, 256]"""
        t = self.op('Transpose', [x], perm=[0, 2, 1, 3])
        return self.op('Reshape', [t, self.const([1, -1, D])])

    def attend(self, q, k, v, key, mask=None):
        """q [1,8,1,32] (already scaled), k/v [1,8,T,32]; one query attends to every key (causal by construction).
        [mask] [T] is added to the scores (the self-attention cache's dummy slot)."""
        scores = self.op('MatMul', [q, self.op('Transpose', [k], perm=[0, 1, 3, 2])])
        if mask: scores = self.op('Add', [scores, mask])
        probs = self.op('Softmax', [scores], axis=-1)
        return self.linear(self.merge(self.op('MatMul', [probs, v])), key + '.out_proj')


def value_info(name, dtype, shape):
    return helper.make_tensor_value_info(name, dtype, shape)


def build_cross(w):
    g = Graph(w)
    outputs = []
    for i in range(LAYERS):
        for p in ('k', 'v'):
            out = f'cross_{p}_{i}'
            y = g.linear('encoder_hidden_states', f'layers.{i}.encoder_attn.{p}_proj')
            r = g.op('Reshape', [y, g.const([1, -1, HEADS, HEAD])])
            g.op('Transpose', [r], outputs=[out], perm=[0, 2, 1, 3])
            outputs.append(value_info(out, TensorProto.FLOAT, [1, HEADS, 'S', HEAD]))
    graph = helper.make_graph(g.nodes, 'p2t_cross', [value_info('encoder_hidden_states', TensorProto.FLOAT, [1, 'S', ENC])], outputs, g.inits)
    return helper.make_model(graph, opset_imports=[helper.make_opsetid('', 17)], producer_name='photo-to-docs p2t_kv.py')


def build_step(w):
    g = Graph(w)
    inputs = [value_info('input_id', TensorProto.INT64, [1, 1])]
    for i in range(LAYERS):
        for p in ('k', 'v'):
            inputs.append(value_info(f'past_{p}_{i}', TensorProto.FLOAT, [1, HEADS, 'P', HEAD]))
    for i in range(LAYERS):
        for p in ('k', 'v'):
            inputs.append(value_info(f'cross_{p}_{i}', TensorProto.FLOAT, [1, HEADS, 'S', HEAD]))
    # The cache starts with one dummy slot (zeros), so no tensor is ever empty; attention gives it exactly zero weight.
    # Position = cached tokens = cache length - 1, read from the cache's shape.
    cached = g.op('Shape', ['past_k_0'], start=2, end=3)
    pos = g.op('Add', [cached, g.const([POSITION_OFFSET - 1])])
    keys = g.op('Add', [cached, g.const([1])])  # key length after this token
    slots = g.op('Range', [g.const(0), g.op('Squeeze', [keys, g.const([0])]), g.const(1)])
    g.mask = g.op('Where', [g.op('Equal', [slots, g.const(0)]), g.const(np.float32(-1e9), np.float32), g.const(np.float32(0), np.float32)])
    token = g.op('Gather', [g.weight('embed_tokens.weight'), 'input_id'], axis=0)  # [1,1,256]
    token = g.op('Mul', [token, g.const(np.float32(np.sqrt(D)), np.float32)])
    position = g.op('Gather', [g.weight('embed_positions.weight'), pos], axis=0)  # [1,256]
    h = g.norm(g.op('Add', [token, position]), 'layernorm_embedding')
    scale = g.const(np.float32(HEAD ** -0.5), np.float32)
    outputs = []
    for i in range(LAYERS):
        a = f'layers.{i}.self_attn'
        q = g.heads(g.op('Mul', [g.linear(h, a + '.q_proj'), scale]))
        k_new, v_new = g.heads(g.linear(h, a + '.k_proj')), g.heads(g.linear(h, a + '.v_proj'))
        k = g.op('Concat', [f'past_k_{i}', k_new], outputs=[f'present_k_{i}'], axis=2)
        v = g.op('Concat', [f'past_v_{i}', v_new], outputs=[f'present_v_{i}'], axis=2)
        outputs += [value_info(f'present_k_{i}', TensorProto.FLOAT, [1, HEADS, 'P1', HEAD]),
                    value_info(f'present_v_{i}', TensorProto.FLOAT, [1, HEADS, 'P1', HEAD])]
        h = g.norm(g.op('Add', [h, g.attend(q, k, v, a, g.mask)]), f'layers.{i}.self_attn_layer_norm')
        c = f'layers.{i}.encoder_attn'
        q = g.heads(g.op('Mul', [g.linear(h, c + '.q_proj'), scale]))
        h = g.norm(g.op('Add', [h, g.attend(q, f'cross_k_{i}', f'cross_v_{i}', c)]), f'layers.{i}.encoder_attn_layer_norm')
        f = g.linear(g.op('Relu', [g.linear(h, f'layers.{i}.fc1')]), f'layers.{i}.fc2')
        h = g.norm(g.op('Add', [h, f]), f'layers.{i}.final_layer_norm')
    logits3 = g.linear(h, 'output_projection', bias=False)  # [1,1,1200]
    g.op('Reshape', [logits3, g.const([1, VOCAB])], outputs=['logits'])
    g.op('ArgMax', ['logits'], outputs=['token'], axis=-1, keepdims=0, select_last_index=0)
    g.op('ReduceMax', [g.op('Softmax', ['logits'], axis=-1)], outputs=['prob'], axes=[-1], keepdims=0)
    outputs = [value_info('logits', TensorProto.FLOAT, [1, VOCAB]), value_info('token', TensorProto.INT64, [1]),
               value_info('prob', TensorProto.FLOAT, [1])] + outputs
    graph = helper.make_graph(g.nodes, 'p2t_step', inputs, outputs, g.inits)
    return helper.make_model(graph, opset_imports=[helper.make_opsetid('', 17)], producer_name='photo-to-docs p2t_kv.py')


if __name__ == '__main__':
    ap = argparse.ArgumentParser()
    ap.add_argument('--decoder', required=True)
    ap.add_argument('--out', required=True)
    a = ap.parse_args()
    out = pathlib.Path(a.out)
    out.mkdir(parents=True, exist_ok=True)
    w = read_weights(a.decoder)
    for name, model in (('p2t-cross.onnx', build_cross(w)), ('p2t-step.onnx', build_step(w))):
        onnx.checker.check_model(model)
        onnx.save(model, out / name)
        print(name, round((out / name).stat().st_size / 1e6, 1), 'MB')
