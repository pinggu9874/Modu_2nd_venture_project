package safety.delivery
object FieldPolicyChecks {
    @JvmStatic fun main(args:Array<String>){
        var n=0;fun expect(v:Boolean){check(v);n++}
        for(code in listOf(0,408,425,429,500,502,503))expect(FieldPolicy.retryable(code))
        for(code in listOf(200,400,401,403,404,409,413,415,507))expect(!FieldPolicy.retryable(code))
        for(i in 1..12){expect(FieldPolicy.retryDelay(i) in 1000L..60000L);if(i>1)expect(FieldPolicy.retryDelay(i)>=FieldPolicy.retryDelay(i-1))}
        expect(FieldPolicy.validLocation(0.0,0.0,1.0));expect(FieldPolicy.validLocation(-90.0,180.0,100000.0))
        expect(!FieldPolicy.validLocation(Double.NaN,0.0,1.0));expect(!FieldPolicy.validLocation(0.0,Double.POSITIVE_INFINITY,1.0));expect(!FieldPolicy.validLocation(91.0,0.0,0.0));expect(!FieldPolicy.validLocation(0.0,0.0,-1.0))
        println("FieldPolicyChecks passed: $n")
    }
}
