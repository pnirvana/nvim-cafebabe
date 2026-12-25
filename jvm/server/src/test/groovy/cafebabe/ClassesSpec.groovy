package cafebabe

import spock.lang.Specification

class ClassesSpec extends Specification {
    def "match quality: #query in #name is #quality"() {
        expect:
        Classes.quality(name, query) == quality

        where:
        name                                        | query        || quality
        'Controller'                                | 'Controller' || 1
        'Controller'                                | 'controller' || 101
        'string'                                    | 'string'     || 101
        'ControllerAdvice'                          | 'Controller' || 201
        'ControllerAdvice'                          | 'controller' || 301
        'sync_return'                               | 's'          || 301
        'OrderCommandHandlers'                      | 'ordha'      || 402
        'OrderCommandHandlers'                      | 'OrdHa'      || 402
        'OrderCommandHandlers'                      | 'ocha'       || 403
        'RestTemplate'                              | 'ResTemp'    || 402
        'ProductController'                         | 'prodcon'    || 402
        'NullPointerException'                      | 'nupoex'     || 403
        'NullPointerException'                      | 'NPE'        || 403
        'OrderController'                           | 'controller' || 501
        'HTTPClient'                                | 'client'     || 501
        'Base64Codec'                               | '64'         || 501
        'OrderCommandHandlers'                      | 'comha'      || 502
        'Recontrollerish'                           | 'controller' || 601
        'OrderServiceWithRepositoriesConfiguration' | 'ordha'      || -1
        'ConcurrentRollerTool'                      | 'controller' || -1
        'ProductController'                         | 'ProdOn'     || -1
        'Price'                                     | 'xyz'        || -1
    }

    def "fewer pieces rank first"() {
        expect:
        Classes.quality('OrderHandler', 'ordha') < Classes.quality('OrderCommandHandlers', 'ocoha')
    }
}
