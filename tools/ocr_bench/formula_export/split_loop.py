"""Splits paddle2onnx's PP-FormulaNet_plus-S export (one graph whose decoding runs inside a Loop op) into
  encoder.onnx  image -> every initial loop state + the encoder hidden states
  step.onnx     one decoding step (3 tokens, parallel_step=3): loop state in -> next loop state out, plus the
                probability of each new token (softmax max over the 50,000-token vocabulary) as `token_probs` [N, 3]
so the app can run steps one at a time: a repetition guard, a confidence score, progress and cancellation between
steps. The step math is the loop body unchanged.

    python split_loop.py --model benchmark/formula/onnx/p2o/model.onnx --out benchmark/formula/onnx/split
"""
import argparse, pathlib
import onnx
from onnx import helper, numpy_helper, TensorProto

ap = argparse.ArgumentParser(); ap.add_argument('--model', required=True); ap.add_argument('--out', required=True)
a = ap.parse_args()
out = pathlib.Path(a.out); out.mkdir(parents=True, exist_ok=True)
m = onnx.load(a.model)
g = m.graph
loop = next(n for n in g.node if n.op_type == 'Loop')
body = next(x for x in loop.attribute if x.name == 'body').g
producer = {o: n for n in g.node for o in n.output}


def outer_refs(graph, known):
    refs = set()
    known = set(known) | {i.name for i in graph.input} | {x.name for x in graph.initializer}
    for n in graph.node:
        refs |= {x for x in n.input if x and x not in known}
        for attr in n.attribute:
            if attr.type == onnx.AttributeProto.GRAPH:
                refs |= outer_refs(attr.g, known | {o for n2 in graph.node for o in n2.output})
        known |= set(n.output)
    return refs


refs = outer_refs(body, set())
weights = sorted(r for r in refs if producer[r].op_type == 'Constant')
computed = sorted(r for r in refs if producer[r].op_type != 'Constant')
print('step weights', len(weights), 'computed outer inputs', computed)

# ---- encoder: everything except the Loop; outputs = initial loop values + computed outer refs
states = list(loop.input[1:])          # cond + 29 carried values
enc_outputs = []
seen = set()
for name in states + computed:
    if name not in seen: seen.add(name); enc_outputs.append(name)
enc_nodes = [n for n in g.node if n is not loop and not (n.op_type == 'Constant' and n.output[0] in weights and n.output[0] not in
             {x for n2 in g.node if n2 is not loop for x in n2.input})]
enc_names = [f'state_{i}' for i in range(len(states))] + ['hidden']
assert len(enc_outputs) == len(enc_names), 'a state is also the hidden input'
enc_nodes += [helper.make_node('Identity', [src], [dst], name=f'enc_{dst}') for src, dst in zip(enc_outputs, enc_names)]
types = {bi.name: bi.type for bi in body.input}
enc_value_info = []
for src, dst in zip(enc_outputs, enc_names):
    v = helper.make_tensor_value_info(dst, types[src].tensor_type.elem_type if src in types else TensorProto.FLOAT, None)
    enc_value_info.append(v)
encoder = helper.make_graph(enc_nodes, 'ppfn_encoder', list(g.input), enc_value_info)
em = helper.make_model(encoder, opset_imports=m.opset_import, ir_version=m.ir_version)

# ---- step: loop body; weights become initializers
inits = [numpy_helper.from_array(numpy_helper.to_array(producer[w].attribute[0].t), w) for w in weights]
step_inputs = [helper.make_tensor_value_info('iter', TensorProto.INT64, [1])]
renames = {}
step_inputs += list(body.input[1:])
step_inputs += [helper.make_tensor_value_info(c, TensorProto.FLOAT, None) for c in computed]
nodes = []
for n in body.node:
    n2 = onnx.NodeProto(); n2.CopyFrom(n)
    for i, x in enumerate(n2.input):
        if x in renames: n2.input[i] = renames[x]
    nodes.append(n2)
outputs = list(body.output)
# token_probs: softmax max of the three new positions' logits (the tensor the argmax reads).
argmaxes = [n for n in body.node if n.op_type == 'ArgMax']
print('ArgMax nodes in body:', [(n.name, list(n.input)) for n in argmaxes])
logits = argmaxes[0].input[0]
concat = next(n for n in body.node if 'p2o.sub_block.pd_op.concat.4.0' in n.output)
print('ids concat inputs:', list(concat.input))
nodes += [
    helper.make_node('Softmax', [logits], ['step_softmax'], axis=-1, name='step_softmax'),
    helper.make_node('ReduceMax', ['step_softmax'], ['token_probs'], keepdims=0, name='step_token_probs',
                     **({} if m.opset_import[0].version >= 18 else {'axes': [-1]})),
]
if m.opset_import[0].version >= 18:
    inits.append(numpy_helper.from_array(__import__('numpy').array([-1], dtype='int64'), 'step_axis_last'))
    nodes[-1].input.append('step_axis_last')
nodes.append(helper.make_node('Identity', ['p2o.sub_block.pd_op.add.33.0'], ['new_tokens'], name='step_new_tokens'))
# Clean interface: inputs iter, state_0..state_29 (state_0 = loop condition), hidden; outputs next_0..next_29 feed the
# next step's state_0..state_29 one to one.
# If-branch subgraphs refer to body values by name, so the old names are kept and fed from the new inputs.
nodes = [helper.make_node('Identity', [f'state_{i}'], [body.input[i + 1].name], name=f'step_state_{i}') for i in range(len(body.input) - 1)] \
    + [helper.make_node('Identity', ['hidden'], [computed[0]], name='step_hidden'),
       helper.make_node('Identity', ['iter'], [body.input[0].name], name='step_iter')] + nodes
for i, o in enumerate(body.output):
    nodes.append(helper.make_node('Identity', [o.name], [f'next_{i}'], name=f'step_next_{i}'))
step_inputs = [helper.make_tensor_value_info('iter', TensorProto.INT64, [1])]
for i in range(len(body.input) - 1):
    # Shapes are left open: initial states are scalars or empty, and grow from step to step.
    step_inputs.append(helper.make_tensor_value_info(f'state_{i}', body.input[i + 1].type.tensor_type.elem_type, None))
step_inputs.append(helper.make_tensor_value_info('hidden', TensorProto.FLOAT, None))
outputs = []
for i, o in enumerate(body.output):
    outputs.append(helper.make_tensor_value_info(f'next_{i}', o.type.tensor_type.elem_type, None))
outputs += [helper.make_tensor_value_info('token_probs', TensorProto.FLOAT, None),
            helper.make_tensor_value_info('new_tokens', TensorProto.INT64, None)]
step = helper.make_graph(nodes, 'ppfn_step', step_inputs, outputs, initializer=inits)
sm = helper.make_model(step, opset_imports=m.opset_import, ir_version=m.ir_version)
onnx.save(em, str(out / 'encoder.onnx'))
onnx.save(sm, str(out / 'step.onnx'))
print('encoder outputs:', [x.name for x in em.graph.output])
print('step inputs:', [x.name for x in sm.graph.input])
print('step outputs:', [x.name for x in sm.graph.output])

# ---- fold the embedding's padding mask (Mul of two constants, 77 MB and 19M multiplications per step) into one table
sm = onnx.load(str(out / 'step.onnx'))
init = {x.name: x for x in sm.graph.initializer}
for node in list(sm.graph.node):
    if node.op_type != 'Mul' or len(node.input) != 2: continue
    a_name, b_name = node.input
    def const(name):
        if name in init: return numpy_helper.to_array(init[name])
        src = next((n for n in sm.graph.node if n.op_type == 'Constant' and n.output[0] == name), None)
        return numpy_helper.to_array(src.attribute[0].t) if src is not None else None
    a_val, b_val = const(a_name), const(b_name)
    if a_val is None or b_val is None or a_val.size < 1_000_000: continue
    folded = numpy_helper.from_array((a_val * b_val).astype(a_val.dtype), node.output[0] + '_folded')
    sm.graph.initializer.append(folded)
    for n in sm.graph.node:
        for i, x in enumerate(n.input):
            if x == node.output[0]: n.input[i] = folded.name
    sm.graph.node.remove(node)
    print('folded', node.name, a_name, b_name, a_val.shape)
# drop constants and initializers nothing uses any more
used = set()
def collect(graph):
    for n in graph.node:
        used.update(n.input)
        for attr in n.attribute:
            if attr.type == onnx.AttributeProto.GRAPH: collect(attr.g)
collect(sm.graph)
for n in [n for n in sm.graph.node if n.op_type == 'Constant' and n.output[0] not in used]: sm.graph.node.remove(n)
for x in [x for x in sm.graph.initializer if x.name not in used]: sm.graph.initializer.remove(x)
onnx.save(sm, str(out / 'step.onnx'))
print('step.onnx', (out / 'step.onnx').stat().st_size // 1_000_000, 'MB')
