// Bind authenticated requests to the displayed account. No identity or secrets
// are persisted here; uncertain commands remain in their existing outboxes.
let epoch=0
export function advanceAccountEpoch(){epoch++}
export async function accountFetch(url,options={}){
 const started=epoch
 const headers=new Headers(options.headers),actor=headers.get('X-Workflow-Actor')
 const response=await globalThis.fetch(url,options)
 if(actor&&[401,403].includes(response.status)){
  let code;try{code=(await response.clone().json())?.code}catch{}
  if(started===epoch)window.dispatchEvent(new CustomEvent('account-invalidated',{detail:{actor:Number(actor),status:response.status,code}}))
 }
 return response
}
