// Private local voice transport; local pinned assets only, no remote network or microphone.
let port, worker, mode, active = null, ready = false;
function send(message) { port?.postMessage(JSON.stringify(message)); }
function dispose() { worker?.terminate(); worker = null; ready = false; mode = null; }
function start(threads) {
  dispose();
  mode = threads;
  worker = new Worker(new URL("./worker.mjs", import.meta.url), {type:"module"});
  worker.onerror = (e) => { send({type:"error",id:active?.id,reason:!ready ? String(e.message || "Worker failed to start") : undefined}); active=null; dispose(); };
  worker.onmessage = ({data:m}) => {
    if(m.type === "progress") { send({type:"loading",stage:m.stage}); return; }
    if(m.type === "ready") {
      ready = true;
      send({type:"ready",threads:m.threads});
      if(active) worker.postMessage(active);
    } else if(m.type === "error") {
      if(m.id === undefined || m.id === active?.id) {
        send({type:"error",id:active?.id,reason:!ready ? String(m.message || "Runtime initialization failed") : undefined});
        active = null;
        dispose();
      }
    } else if(m.id === active?.id && m.type === "chunk") {
      const bytes = new Uint8Array(m.audio.length*2);
      const view = new DataView(bytes.buffer);
      for(let i=0;i<m.audio.length;i++) view.setInt16(i*2, Math.round(Math.max(-1,Math.min(1,m.audio[i]))*32767),true);
      // Bound each message and let Android queue PCM asynchronously.
      for(let i=0;i<bytes.length;i+=32768) {
        let b = "";
        const part = bytes.subarray(i,i+32768);
        for(let j=0;j<part.length;j+=4096) b += String.fromCharCode(...part.subarray(j,j+4096));
        send({type:"pcm",id:m.id,data:btoa(b)});
      }
    } else if(m.type === "done" && m.id === active?.id) {
      send({type:"done",id:m.id});
      active = null;
    }
  };
  worker.postMessage({type:"init",base:new URL("./model/",import.meta.url).href,threads});
}
function receive(m) {
  if(m.type==="stop") {
    active = null;
    worker?.postMessage({type:"stop"});
  } else if(m.type==="synth") {
    active = {type:"synth",id:m.id,text:m.text,lang:m.lang,voice:m.voice,opts:{speed:m.speed,seed:0}};
    if(!worker || mode!==m.threads) start(m.threads);
    else if(ready) worker.postMessage(active);
  }
}
window.addEventListener("message", event => {
  if(port || event.data!=="luimas-voice" || event.ports.length!==1) return;
  port=event.ports[0];
  port.onmessage=({data})=>{ try { receive(JSON.parse(data)); } catch (e) { send({type:"error",id:active?.id,reason:!ready ? String(e.message || "Worker startup failed") : undefined}); } };
  port.start();
  send({type:"host-ready"});
});
