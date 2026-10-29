import { serve } from "https://deno.land/std@0.168.0/http/server.ts";
import { createClient } from "https://esm.sh/@supabase/supabase-js@2.7.1";

// 1 = VidLink, 2 = VidSrc Primary, 3 = VidSrc Alt, 4 = SmashyStream
const MIRRORS = {
  1: ['vidlink.pro'],
  2: ['vidsrc.sh', 'vidsrcme.ru', 'vidsrcme.su', 'vidsrc-me.ru', 'vsrc.su', 'vidsrc2.ru'],
  3: ['vsrc.su', 'vidsrc-embed.ru', 'vidsrc-embed.su', 'vidsrc.sh'],
  4: ['embed.smashystream.com']
};

async function checkDomain(domain: string) {
  try {
    const controller = new AbortController();
    const timeoutId = setTimeout(() => controller.abort(), 6000);
    // Ping a lightweight path to verify it's up
    const res = await fetch(`https://${domain}/`, { 
        signal: controller.signal,
        headers: { 'User-Agent': 'StreamIndex-HealthCheck/1.0' }
    });
    clearTimeout(timeoutId);
    return res.status >= 200 && res.status < 400;
  } catch (e) {
    return false;
  }
}

serve(async (req) => {
  const supabaseUrl = Deno.env.get('SUPABASE_URL') ?? '';
  const supabaseServiceKey = Deno.env.get('SUPABASE_SERVICE_ROLE_KEY') ?? '';
  const supabase = createClient(supabaseUrl, supabaseServiceKey);

  const updates = [];

  for (const [idStr, mirrors] of Object.entries(MIRRORS)) {
    const id = parseInt(idStr);
    let workingDomain = null;

    for (const domain of mirrors) {
      const isAlive = await checkDomain(domain);
      if (isAlive) {
        workingDomain = domain;
        break; // Stop at the first working domain
      }
    }

    if (workingDomain) {
      await supabase
        .from('streaming_servers')
        .update({ domain: workingDomain, is_active: true })
        .eq('id', id);
      updates.push({ id, domain: workingDomain, status: 'active' });
    } else {
      await supabase
        .from('streaming_servers')
        .update({ is_active: false })
        .eq('id', id);
      updates.push({ id, status: 'offline' });
    }
  }

  return new Response(JSON.stringify({ success: true, updates }), {
    headers: { "Content-Type": "application/json" },
  });
});