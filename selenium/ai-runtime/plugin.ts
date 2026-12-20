/** The shared Node control source and runtime module come from the trusted launcher. */
export function seleniumRuntimePlugin(steps:unknown[],options:{
  origin:string;runtimeModule:string;browser?:'chrome'|'chromium';user?:number;iteration?:number;
},nodeControlSource:string):string {
  const {origin,runtimeModule,browser='chrome',user=1,iteration=1}=options;
  if(browser!=='chrome'&&browser!=='chromium')throw Error('Unsupported reviewed browser');
  const url=new URL(origin);
  if(!['http:','https:'].includes(url.protocol)||url.origin!==origin)throw Error('Expected canonical reviewed origin');
  if(![user,iteration].every(n=>Number.isSafeInteger(n)&&n>0))throw Error('Expected a positive user and iteration');
  return `import {startSeleniumDriver} from ${JSON.stringify(runtimeModule)};
const runtimeModule=${JSON.stringify(runtimeModule)};
${nodeControlSource}
const driver=await startSeleniumDriver(${JSON.stringify(origin)},secrets,stop.signal,${JSON.stringify(browser)});
try {
  await runControls(${JSON.stringify(steps)},driver,${JSON.stringify({user,iteration})});
} finally { await driver.close(); }
`;
}
