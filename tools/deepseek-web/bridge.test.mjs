import {test} from 'node:test';
import assert from 'node:assert/strict';
import {nativeFetch, runBridge} from './bridge.mjs';

test('native transport preserves response streaming, upload bytes and headers', async () => {
  let uploaded = '';
  const chunks = ['hello ', 'world'];
  let closed = false;
  const mock = {
    beginUpload: () => '1',
    appendUpload: (_, data) => {uploaded += Buffer.from(data,'base64').toString();},
    dropUpload: () => {},
    open: (url, method, headers, upload) => {
      assert.equal(url,'https://chat.deepseek.com/test');
      assert.equal(method,'POST');
      assert.equal(JSON.parse(headers).authorization,'Bearer test-only');
      assert.equal(upload,'1');
      return JSON.stringify({id:'2', status:200, headers:{'content-type':'text/plain'}});
    },
    read: () => JSON.stringify(chunks.length ? {data:Buffer.from(chunks.shift()).toString('base64')} : {done:true}),
    closeFetch: () => {closed = true;}
  };
  const r = await nativeFetch(mock)('https://chat.deepseek.com/test',{method:'POST',headers:{authorization:'Bearer test-only'},body:'sample'});
  assert.equal(r.status,200);
  assert.equal(await r.text(),'hello world');
  assert.equal(uploaded,'sample');
  assert.equal(closed,true);
});

test('SDK uses the explicit token and never password login on rejection', async () => {
  const paths=[], output=[];
  const token='unit-test-only-token';
  const body=JSON.stringify({model:'deepseek-chat',messages:[{role:'user',content:'hi'}]});
  let status=0, ended=false;
  let next=0;
  const native={
    info:()=>JSON.stringify({method:'POST',path:'/v1/chat/completions',token,bodyLength:body.length}),
    requestChunk:(offset)=>body.slice(offset),
    beginUpload:()=>String(++next),appendUpload:()=>{},dropUpload:()=>{},
    open:(url,method,headers)=>{
      paths.push(url);
      assert.equal(JSON.parse(headers).authorization,'Bearer '+token);
      return JSON.stringify({id:String(++next),status:401,headers:{}});
    },
    read:()=>JSON.stringify({done:true}),closeFetch:()=>{},
    resultStart:(s)=>{status=s;},resultChunk:(b)=>output.push(Buffer.from(b,'base64')),
    resultEnd:()=>{ended=true;},resultFail:()=>{assert.fail('bridge failed');}
  };
  await runBridge(native);
  assert.ok(paths.length>0);
  assert.ok(paths.every(p=>!p.includes('/users/login')));
  assert.ok(status>=400);
  assert.equal(ended,true);
  assert.ok(Buffer.concat(output).length>0);
});
