import assert from 'node:assert/strict'
import test from 'node:test'

import { parseProjectPageContent } from '../src/utils/projectPageContent.ts'

test('extracts a pasted acceptance table between ordinary text blocks', () => {
  const content = [
    '交付验收记录',
    '',
    '| 功能编号 | 实测结果 | 结论 |',
    '| --- | --- | --- |',
    '| F1 | 已查到三条记录 | 通过 |',
    '| F2 | | 待验收 |',
    '',
    '复验日期待定。',
  ].join('\r\n')

  assert.deepEqual(parseProjectPageContent(content), [
    { kind: 'text', text: '交付验收记录\n' },
    {
      kind: 'table',
      headers: ['功能编号', '实测结果', '结论'],
      rows: [['F1', '已查到三条记录', '通过'], ['F2', '', '待验收']],
    },
    { kind: 'text', text: '\n复验日期待定。' },
  ])
})

test('preserves ordinary pipe-delimited text when the separator is absent or mismatched', () => {
  const content = '项目目标\n\n设备 | 状态\n| --- |\n按编号查看。'

  assert.deepEqual(parseProjectPageContent(content), [{ kind: 'text', text: content }])
})

test('keeps escaped pipes and markup literal in editable cell content', () => {
  const content = '名称 | 备注\n:--- | ---:\nA\\|B | <b>待验收</b>'

  assert.deepEqual(parseProjectPageContent(content), [
    { kind: 'table', headers: ['名称', '备注'], rows: [['A|B', '<b>待验收</b>']] },
  ])
})

test('keeps a fenced table example as copyable plain text', () => {
  const example = '表格写法示例\n~~~markdown\n| 功能编号 | 结论 |\n| --- | --- |\n| F1 | 待验收 |\n~~~\n'
  const table = '| 编号 | 结论 |\n| --- | --- |\n| F1 | 通过 |'

  assert.deepEqual(parseProjectPageContent(example + '\n' + table), [
    { kind: 'text', text: example },
    { kind: 'table', headers: ['编号', '结论'], rows: [['F1', '通过']] },
  ])
})
