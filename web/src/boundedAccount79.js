import {accountFetch} from './accountBoundary.js'

// Bound the request AND response-body read; caller cancellation still wins.
export async function boundedAccount79(url,options={},timeoutMs=8000){
 const controller=new AbortController(),parent=options.signal
 const cancel=()=>controller.abort(parent.reason)
 if(parent?.aborted)cancel();else parent?.addEventListener('abort',cancel,{once:true})
 const timer=setTimeout(()=>controller.abort(new DOMException('서버 응답 시간 초과','TimeoutError')),timeoutMs)
 try{
  const response=await accountFetch(url,{...options,signal:controller.signal})
  const data=await response.json()
  if(controller.signal.aborted)throw controller.signal.reason
  return {response,data}
 }finally{clearTimeout(timer);parent?.removeEventListener('abort',cancel)}
}
