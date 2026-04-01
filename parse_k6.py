import json, glob, sys

def analyze():
    files = glob.glob("perf/results/phase*.json*")
    print(f"Found {len(files)} files to analyze")
    
    for fp in sorted(files):
        durations = {'dashboard': [], 'lotto_overview': [], 'lotto_entries': []}
        fails = 0
        total = 0
        with open(fp, 'r') as f:
            for line in f:
                if not line.strip(): continue
                data = json.loads(line)
                if data.get('type') == 'Point':
                    metric = data.get('metric')
                    if metric == 'http_req_duration':
                        sc = data['data']['tags'].get('scenario')
                        if sc in durations:
                            durations[sc].append(data['data']['value'])
                    elif metric == 'http_req_failed':
                        fails += data['data']['value']
                        total += 1
        
        print(f"=== {fp} ===")
        if total > 0:
            print(f"Fail rate: {fails / total * 100:.2f}% (fails: {fails}, total: {total})")
        else:
            print("No failure data point found")
            
        for s, vals in durations.items():
            if not vals: 
                print(f"{s} has no values")
                continue
            vals.sort()
            avg = sum(vals) / len(vals)
            p95 = vals[int(len(vals) * 0.95)]
            print(f"{s} avg: {avg:.2f}ms, p95: {p95:.2f}ms")

if __name__ == "__main__":
    analyze()
