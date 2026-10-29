// 把 uiautomator dump 出来的 xml 里的可见文本按顺序打出来（冒烟用）。
// 用法: node tools/ui-texts.mjs <ui.xml 路径>
import fs from 'node:fs';

const file = process.argv[2];
if (!file) {
  console.error('usage: node tools/ui-texts.mjs <ui.xml>');
  process.exit(2);
}
const xml = fs.readFileSync(file, 'utf8');

const nodes = [...xml.matchAll(/<node\b[^>]*>/g)].map((m) => m[0]);
const items = [];
for (const node of nodes) {
  const text = (node.match(/\btext="([^"]*)"/) || [, ''])[1];
  const desc = (node.match(/\bcontent-desc="([^"]*)"/) || [, ''])[1];
  if (!text && !desc) continue;
  const bounds = (node.match(/\bbounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"/) || []);
  const cx = bounds.length ? Math.round((+bounds[1] + +bounds[3]) / 2) : -1;
  const cy = bounds.length ? Math.round((+bounds[2] + +bounds[4]) / 2) : -1;
  items.push({ text: text || desc, cx, cy });
}
for (const it of items) console.log(`${it.text}  @(${it.cx},${it.cy})`);
console.log(`--- ${items.length} nodes with text ---`);
