package cafebabe

import spock.lang.Specification

class ClassesSpec extends Specification {
    def "match quality: #query in #name is #quality"() {
        expect:
        Classes.quality(name, query, loose) == quality

        where:
        name                 | query          | loose || quality
        'Controller'         | 'Controller'   | false || 0
        'Controller'         | 'controller'   | false || 1
        'ControllerAdvice'   | 'Controller'   | false || 2
        'sync_return'        | 's'            | false || 3
        'string'             | 'string'       | false || 1
        'ControllerAdvice'   | 'controller'   | false || 3
        'OrderController'    | 'controller'   | false || 4
        'OrderController'    | 'OrdCon'       | false || 4
        'RestTemplate'       | 'ResTemp'      | false || 4
        'HTTPClient'         | 'client'       | false || 4
        'Base64Codec'        | '64'           | false || 4
        'Recontrollerish'    | 'controller'   | false || 5
        'ConcurrentRollerTool' | 'controller'   | false || -1
        'ConcurrentRollerTool' | 'controller'   | true  || 6
        'Price'              | 'xyz'          | true  || -1
    }

    def "camel humps need each part at a word start"() {
        expect:
        Classes.humps('ProductController', 'ProdCon')
        Classes.humps('ProductController', 'prodCon')
        !Classes.humps('ProductController', 'ProdOn')
        !Classes.humps('ProductController', 'prodcon')
    }
}
